package io.moonshot.nativeassistant;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Process;
import android.os.SystemClock;
import io.homeassistant.companion.android.microwakeword.MicroWakeWord;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

final class WakeCapture implements Runnable {
    interface Listener {
        void triggered(long id);
        void captured(long id, short[] samples);
        void stopped(WakeCapture capture, String failure);
    }

    static final int RATE = 16000;
    private static final int FRAME = 160;
    private static final AtomicLong wakeIds = new AtomicLong();
    private final Context context;
    private final Models model;
    private final float threshold;
    private final Listener listener;
    private volatile boolean running = true;
    private volatile long finishedId;
    private AudioRecord recording;

    WakeCapture(Context context, Models model, float threshold, Listener listener) {
        this.context = context;
        this.model = model;
        this.threshold = threshold;
        this.listener = listener;
    }

    synchronized void stop() {
        running = false;
        if (recording != null && recording.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
            recording.stop();
        }
    }

    void rearm(long id) { finishedId = id; }

    @Override @SuppressLint("MissingPermission") public void run() {
        AudioRecord recorder = null;
        String failure = null;
        try (MicroWakeWord detector = model.open(context, threshold)) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            warmUp(detector);
            synchronized (this) {
                if (!running) return;
                int size = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
                if (size <= 0) throw new IllegalStateException("16 kHz input unavailable, code=" + size);
                recorder = new AudioRecord(MediaRecorder.AudioSource.MIC, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(size, 3200));
                recording = recorder;
                if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                    throw new IllegalStateException("AudioRecord initialization failed");
                }
                recorder.startRecording();
                if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("Microphone did not enter recording state");
                }
            }
            Diagnostics.log("Mic started source=MIC rate=16000 frames=10ms model=" + model
                + " threshold=" + threshold + Diagnostics.screen(context));
            listen(recorder, detector);
        } catch (Exception | LinkageError error) {
            if (running) failure = error.toString();
        } finally {
            synchronized (this) {
                recording = null;
                if (recorder != null) recorder.release();
            }
            Diagnostics.log("Mic released" + (failure == null ? "" : " error=" + failure));
            listener.stopped(this, failure);
        }
    }

    private void warmUp(MicroWakeWord detector) {
        long start = SystemClock.elapsedRealtime();
        Random noise = new Random(71);
        short[] frame = new short[FRAME];
        for (int i = 0; i < 400 && running; i++) {
            for (int j = 0; j < FRAME; j++) frame[j] = (short) (noise.nextInt(21) - 10);
            detector.process(frame);
        }
        Diagnostics.log("Native model warmed in " + (SystemClock.elapsedRealtime() - start) + "ms");
    }

    private void listen(AudioRecord recorder, MicroWakeWord detector) {
        AudioRing ring = new AudioRing(2 * RATE);
        short[] frame = new short[FRAME];
        short[] clip = null;
        int preRoll = 0;
        int received = 0;
        int speaking = 0;
        int quiet = 0;
        int offset = 0;
        int peak = 0;
        int frames = 0;
        long id = 0;
        long holdUntil = 0;
        long nextLog = SystemClock.elapsedRealtime() + 5000;
        while (running) {
            int count = recorder.read(frame, offset, FRAME - offset, AudioRecord.READ_BLOCKING);
            if (!running) return;
            if (count < 0) throw new IllegalStateException("AudioRecord.read error=" + count);
            if (count == 0) {
                SystemClock.sleep(10);
                continue;
            }
            offset += count;
            if (offset != FRAME) continue;
            offset = 0;
            long now = SystemClock.elapsedRealtime();
            int amplitude = 0;
            for (short sample : frame) amplitude = Math.max(amplitude, Math.abs((int) sample));
            peak = Math.max(peak, amplitude);
            frames++;
            if (now >= nextLog) {
                var route = recorder.getRoutedDevice();
                var config = recorder.getActiveRecordingConfiguration();
                Diagnostics.log("Mic heartbeat frames=" + frames + " peak=" + peak
                    + " routeType=" + (route == null ? "unknown" : route.getType())
                    + " silenced=" + (config == null ? "unknown" : config.isClientSilenced())
                    + Diagnostics.screen(context));
                nextLog = now + 15000;
                peak = 0;
                frames = 0;
            }
            if (id != 0 && finishedId == id) {
                id = 0;
                clip = null;
                ring.clear();
                detector.reset();
                holdUntil = now + 300;
                Diagnostics.log("Wake detection re-armed after 300ms cooldown");
            }
            if (now < holdUntil) continue;
            if (id == 0) {
                ring.append(frame);
                if (detector.process(frame)) {
                    id = wakeIds.incrementAndGet();
                    preRoll = ring.size();
                    clip = new short[preRoll + 4 * RATE];
                    ring.copyTo(clip);
                    received = 0;
                    speaking = 0;
                    quiet = 0;
                    Diagnostics.log("Wake detected id=" + id + " model=" + model
                        + " preRollMs=" + preRoll / 16 + Diagnostics.screen(context));
                    listener.triggered(id);
                }
            } else if (clip != null) {
                System.arraycopy(frame, 0, clip, preRoll + received, FRAME);
                received += FRAME;
                if (amplitude >= 600) {
                    speaking++;
                    quiet = 0;
                } else {
                    quiet++;
                }
                if (received >= 4 * RATE || (speaking >= 12 && quiet >= 70)) {
                    Diagnostics.log("Command captured id=" + id + " postWakeMs=" + received / 16
                        + " voiceFrames=" + speaking + " preRollMs=" + preRoll / 16);
                    listener.captured(id, Arrays.copyOf(clip, preRoll + received));
                    clip = null;
                }
            }
        }
    }
}
