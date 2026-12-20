package io.moonshot.realtime;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaRecorder;
import android.os.Process;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.LockSupport;

import static io.moonshot.realtime.AppServer.json;

/** A single producer and consumer retain the original order of captured frames. */
final class LiveDiagnosticAudio implements AutoCloseable {
    private static final int RATE = WakeAudio.SAMPLE_RATE;
    private static final int BYTES = RtpDiagnostic.FRAME_BYTES;
    private static final int MAX_FRAMES = 2400;
    private static final int LIVE_BACKLOG_FRAMES = 2;
    private static final long FRAME_NS = 10_000_000L;
    private static final long FIVE_X_NS = FRAME_NS / 5;
    private static final long END_QUIET_NS = 900_000_000L;

    private final Object lock = new Object();
    private final byte[] pcm = new byte[MAX_FRAMES * BYTES];
    private final byte[] silence = new byte[BYTES];
    private final long[] frameEnds = new long[MAX_FRAMES];
    private final boolean[] voiced = new boolean[MAX_FRAMES];
    private final int simulatedDelayMs;
    private final long requestedNs;
    private final MessageDigest submitted = sha256();
    private final File privateCapture;
    private final CompletableFuture<Void> released = new CompletableFuture<>();
    private volatile boolean closed;
    private boolean captureComplete;
    private String captureError = "";
    private long captureRequestedNs;
    private long firstCaptureNs;
    private long connectedNs;
    private long lastVoicedNs;
    private long lowNs, highNs, voicedReadNs, voicedSupplyNs;
    private boolean voicedHardware;
    private int lastVoicedFrame = -1;
    private long drainStartNs;
    private long caughtUpNs;
    private long nextDueNs;
    private int captured;
    private int sent;
    private int startBacklog = -1;
    private int peakBacklog;
    private int gaps;
    private int drainedFrames;
    private boolean hardwareClockUsed;

    LiveDiagnosticAudio(int simulatedDelayMs, File privateCapture) {
        this(simulatedDelayMs, privateCapture, System.nanoTime());
    }

    LiveDiagnosticAudio(int simulatedDelayMs, File privateCapture, long requestedNs) {
        this.simulatedDelayMs = simulatedDelayMs;
        this.privateCapture = privateCapture;
        this.requestedNs = requestedNs;
    }

    String label() { return simulatedDelayMs == 0 ? "Cold" : "Hold-" + simulatedDelayMs; }
    boolean cold() { return simulatedDelayMs == 0; }
    boolean persistent() { return privateCapture == null; }
    long latestEnergyNs() { synchronized (lock) { return lastVoicedNs; } }
    // Snapshot on the control thread. Only numerical timestamps leave the mic pipeline.
    String energyTrace() {
        long low,mid,high,read,supply; boolean hw; int backlog;
        synchronized(lock){
            low=lowNs;mid=lastVoicedNs;high=highNs;read=voicedReadNs;supply=voicedSupplyNs;
            hw=voicedHardware;backlog=captured-sent;
        }
        return " rms120="+low+" rms220="+mid+" rms440="+high+" readNs="+read
                +" supplyNs="+supply+" hardware="+hw+" queuedFrames="+backlog;
    }
    CompletableFuture<Void> released() { return released; }
    boolean captureFailed() { synchronized (lock) { return !captureError.isEmpty(); } }
    boolean captureStarted() { synchronized (lock) { return captureRequestedNs != 0; } }
    boolean timedOut() {
        synchronized (lock) {
            return captureRequestedNs != 0 && System.nanoTime() - captureRequestedNs >= 26_000_000_000L;
        }
    }

    void connected() {
        synchronized (lock) { connectedNs = System.nanoTime(); }
    }

    void startCapture(Runnable ready) {
        synchronized (lock) {
            if (closed || captureRequestedNs != 0) return;
            captureRequestedNs = System.nanoTime();
        }
        new Thread(() -> capture(ready), "moonshot-live-diagnostic-mic").start();
    }

    private void capture(Runnable ready) {
        AudioRecord recorder = null;
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            int channel = AudioFormat.CHANNEL_IN_MONO;
            int format = AudioFormat.ENCODING_PCM_16BIT;
            int min = AudioRecord.getMinBufferSize(RATE, channel, format);
            if (min <= 0) throw new IOException("48 kHz mono microphone unavailable.");
            recorder = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setEncoding(format)
                            .setChannelMask(channel).build())
                    .setBufferSizeInBytes(Math.max(min * 2, BYTES * 8)).build();
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("Microphone initialization failed.");
            if (closed) return;
            var stamp = new AudioTimestamp();
            byte[] frame = new byte[BYTES];
            recorder.startRecording();
            for (int index = 0; !closed && (persistent() || index < MAX_FRAMES); index++) {
                int offset = 0;
                while (offset < BYTES && !closed) {
                    int count = recorder.read(frame, offset, BYTES - offset, AudioRecord.READ_BLOCKING);
                    if (count <= 0) throw new IOException("AudioRecord returned " + count);
                    offset += count;
                }
                if (closed || offset != BYTES) break;
                long now = System.nanoTime();
                boolean timestamped = recorder.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC)
                        == AudioRecord.SUCCESS;
                long frameEndNs = timestamped
                        ? stamp.nanoTime + (long) (index + 1) * FRAME_NS
                            - stamp.framePosition * 1_000_000_000L / RATE
                        : now;
                // Keep a monotonic source-frame clock if the driver first publishes a timestamp mid-clip.
                if (frameEndNs <= 0 || frameEndNs > now + FRAME_NS) {
                    timestamped = false;
                    frameEndNs = now;
                }
                long energy = meanSquare(frame);
                boolean speech = energy >= 220L*220;
                synchronized (lock) {
                    if (closed) break;
                    if (captured - sent == MAX_FRAMES) throw new IOException("Microphone queue overflow.");
                    if (index == 0) firstCaptureNs = Math.max(1, frameEndNs - FRAME_NS);
                    System.arraycopy(frame, 0, pcm, (index % MAX_FRAMES) * BYTES, BYTES);
                    if (index < MAX_FRAMES) {
                        if (index > 0) frameEndNs = Math.max(frameEndNs, frameEnds[index - 1] + 1);
                        frameEnds[index] = frameEndNs;
                        voiced[index] = speech;
                    }
                    hardwareClockUsed |= timestamped;
                    if(energy>=120L*120)lowNs=frameEndNs;
                    if(energy>=440L*440)highNs=frameEndNs;
                    if (speech) {
                        voicedReadNs=now; voicedSupplyNs=0; voicedHardware=timestamped;
                        lastVoicedNs = frameEndNs;
                        lastVoicedFrame = index;
                    }
                    captured = index + 1;
                    peakBacklog = Math.max(peakBacklog, captured - sent);
                    lock.notifyAll();
                }
                if (index == 0) ready.run();
            }
        } catch (IOException | RuntimeException failure) {
            synchronized (lock) { captureError = String.valueOf(failure.getMessage()); }
        } finally {
            if (recorder != null) recorder.release();
            synchronized (lock) {
                captureComplete = true;
                lock.notifyAll();
            }
            released.complete(null);
        }
    }

    private static long meanSquare(byte[] frame) {
        long squares = 0;
        for (int i = 0; i < BYTES; i += 2) {
            int sample = (short) ((frame[i] & 255) | frame[i + 1] << 8);
            squares += (long) sample * sample;
        }
        return squares / (BYTES / 2);
    }

    long supply(ByteBuffer target) {
        long due;
        synchronized (lock) {
            due = nextDueNs;
            if (sent == 0 && (firstCaptureNs == 0
                    || System.nanoTime() < firstCaptureNs + simulatedDelayMs * 1_000_000L)) {
                due = System.nanoTime() + FRAME_NS;
            }
        }
        while (!closed && due > System.nanoTime()) LockSupport.parkNanos(due - System.nanoTime());
        synchronized (lock) {
            long now = System.nanoTime();
            if (!closed && firstCaptureNs != 0 && now >= firstCaptureNs + simulatedDelayMs * 1_000_000L) {
                long deadline = now + 60_000_000L;
                while (!closed && sent == captured && !captureComplete && deadline > System.nanoTime()) {
                    try {
                        long left = deadline - System.nanoTime();
                        if (left > 0) lock.wait(left / 1_000_000L, (int) (left % 1_000_000L));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                now = System.nanoTime();
                if (!closed && sent < captured) {
                    if (sent == 0) {
                        drainStartNs = now;
                        startBacklog = captured;
                    }
                    boolean switchingToLive = caughtUpNs == 0 && captured - sent <= LIVE_BACKLOG_FRAMES;
                    if (switchingToLive) {
                        caughtUpNs = now;
                        drainedFrames = sent;
                    }
                    int offset = (sent % MAX_FRAMES) * BYTES;
                    target.put(pcm, offset, BYTES);
                    if(sent==lastVoicedFrame)voicedSupplyNs=System.nanoTime();
                    if (!persistent()) submitted.update(pcm, offset, BYTES);
                    sent++;
                    long interval = caughtUpNs == 0 ? FIVE_X_NS : FRAME_NS;
                    nextDueNs = switchingToLive || due == 0 ? now + interval
                            : Math.max(due + interval, now);
                    return now;
                }
                if (!closed && sent > 0 && !captureComplete) gaps++;
            }
            target.put(silence);
            nextDueNs = now + FRAME_NS;
            return 0;
        }
    }

    boolean replyCanFinish() {
        synchronized (lock) {
            return caughtUpNs > 0 && sent > 0 && lastVoicedNs > 0
                    && System.nanoTime() - lastVoicedNs >= END_QUIET_NS
                    && sent > lastVoicedFrame;
        }
    }

    @Override public void close() {
        synchronized (lock) {
            closed = true;
            if (captureRequestedNs == 0) released.complete(null);
            if (persistent()) Arrays.fill(pcm, (byte) 0);
            lock.notifyAll();
        }
    }

    JSONObject result(long firstReplyNs) throws IOException {
        byte[] localPcm;
        JSONObject result;
        synchronized (lock) {
            long estimatedSpeechEnd = 0;
            long estimatedSpeechStart = 0;
            int lastSpeechFrame = -1;
            for (int index = 0; index < Math.min(captured, MAX_FRAMES); index++) {
                if (firstReplyNs > 0 && frameEnds[index] >= firstReplyNs) break;
                if (voiced[index]) {
                    if (estimatedSpeechStart == 0) estimatedSpeechStart = frameEnds[index] - FRAME_NS;
                    lastSpeechFrame = index;
                    estimatedSpeechEnd = frameEnds[index];
                }
            }
            Boolean prefixMatches = null;
            localPcm = null;
            if (!persistent()) {
                byte[] expectedPrefix = sha256().digest(Arrays.copyOf(pcm, sent * BYTES));
                prefixMatches = Arrays.equals(expectedPrefix, submitted.digest());
                localPcm = Arrays.copyOf(pcm, captured * BYTES);
            }
            result = json("simulatedDelayMs", simulatedDelayMs, "requestedNs", requestedNs,
                    "captureRequestedNs", captureRequestedNs, "captureStartNs", firstCaptureNs,
                    "connectedNs", connectedNs, "drainStartNs", drainStartNs, "caughtUpNs", caughtUpNs,
                    "estimatedSpeechStartNs", estimatedSpeechStart, "estimatedSpeechEndNs", estimatedSpeechEnd,
                    "captureClock", hardwareClockUsed ? "audio-timestamp" : "read-time",
                    "capturedFrames", captured, "submittedFrames", sent, "drainedFrames", drainedFrames,
                    "firstBacklogFrames", startBacklog, "peakBacklogFrames", peakBacklog,
                    "remainingFrames", captured - sent, "silenceInsertedDuringCapture", gaps,
                    "lastSpeechFrame", lastSpeechFrame, "allDetectedSpeechSubmitted", lastSpeechFrame >= 0 && sent > lastSpeechFrame,
                    "submittedPcmMatchesCapturedPrefix", prefixMatches,
                    "captureError", captureError);
        }
        if (localPcm != null) Files.write(privateCapture.toPath(), localPcm);
        return result;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
