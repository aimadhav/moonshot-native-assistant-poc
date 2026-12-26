package io.moonshot.realtime;

import android.media.AudioFormat;
import android.os.ParcelFileDescriptor;
import livekit.org.webrtc.PeerConnection;
import livekit.org.webrtc.RTCStats;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;

import static io.moonshot.realtime.AppServer.json;

final class RtpDiagnostic {
    static final int FRAME_BYTES = WakeAudio.SAMPLE_RATE / 100 * 2;
    static final int CLIP_BYTES = FRAME_BYTES * 450;
    private static final long FRAME_NS = 10_000_000L;

    private final byte[] clip;
    private final String hash;
    private final String expected;
    private final File output;
    private final int speed;
    private final LiveDiagnosticAudio live;
    private final byte[] silence = new byte[FRAME_BYTES];
    private volatile boolean armed;
    interface Replay {
        void read(ByteBuffer target);
        void decoded(byte[] samples, int rate, int channels, long callbackNs);
    }
    volatile Replay replay;
    volatile LiveRelay monitor;
    private RequestJournal timingJournal;
    private String timingThread;
    private long segmentStart, segmentLast;
    synchronized void measure(RequestJournal log,String owner) {
        timingJournal=log;
        timingThread=owner;
    }
    private void endSegment() {
        if(segmentStart==0)return;
        timingJournal.write("decoded_activity",AppServer.json("thread",timingThread,
                "firstNs",segmentStart,"lastNs",segmentLast));
        segmentStart=0;
    }
    private void measureOutput(byte[] pcm) {
        long now=System.nanoTime();
        if(segmentStart!=0 && now-segmentLast>180000000L)endSegment();
        int count=0;
        for(int i=0;i+1<pcm.length;i+=2) {
            if(Math.abs((int)(short)((pcm[i]&255)|(pcm[i+1]<<8)))>=512 && ++count==8) {
                if(segmentStart==0)segmentStart=now;
                segmentLast=now;
                break;
            }
        }
    }
    private int leadFrames;
    private int leadSent;
    private volatile boolean closed;
    private volatile long firstInputNs;
    private volatile long lastInputNs;
    private volatile long firstReplyNs;
    private volatile long firstCallbackNs;
    private volatile int beforeClipFrames;
    private volatile int clipFrames;
    private volatile boolean wrongFormat;
    private volatile JSONObject codec = new JSONObject();
    private volatile JSONObject statsBeforeInput = new JSONObject();
    private volatile JSONObject statsAfterInput = new JSONObject();
    private boolean traceStarted;
    private String answer = "";
    private String inputTranscript = "";
    private long answerNs;
    private byte[] answerAudio = new byte[192_000 * 5];
    private int answerAudioLength;
    private int playbackRate;
    private int playbackChannels;

    RtpDiagnostic(byte[] clip, String hash, String expected, File output, int speed) {
        if (clip.length != CLIP_BYTES) throw new IllegalArgumentException("Expected 4.5 seconds of PCM");
        this.clip = clip;
        this.hash = hash;
        this.expected = expected;
        this.output = output;
        this.speed = speed;
        this.live = null;
    }

    RtpDiagnostic(String expected, File output, LiveDiagnosticAudio live) {
        this.clip = null;
        this.hash = null;
        this.expected = expected;
        this.output = output;
        this.speed = 5;
        this.live = live;
    }

    String label() { return live != null ? live.label() : speed == 0 ? "Burst" : speed + "x"; }
    LiveDiagnosticAudio live() { return live; }
    boolean persistent() { return live != null && live.persistent(); }

    boolean startPacketTrace(PeerConnection peer) {
        if (persistent() || replay != null) return false;
        try (var descriptor = ParcelFileDescriptor.open(new File(output, label() + ".rtc"),
                ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_CREATE
                        | ParcelFileDescriptor.MODE_TRUNCATE)) {
            traceStarted = peer.startRtcEventLog(descriptor.detachFd(), 8 * 1024 * 1024);
        } catch (IOException | RuntimeException error) {
            traceStarted = false;
        }
        return traceStarted;
    }

    boolean traceStarted() { return traceStarted; }
    long firstAudioNs() { return firstReplyNs; }
    synchronized void resetPlaybackProbe() { firstReplyNs = 0; }
    private long speechEstimate, contextAt;
    private boolean awaitingContext;
    synchronized void onDelegation(String type) {
        if ("delegation.created".equals(type)) {
            speechEstimate = live.latestEnergyNs();
            contextAt = 0;
            awaitingContext = true;
        } else if (awaitingContext && "delegation.context.appended".equals(type)) {
            awaitingContext = false;
            contextAt = System.nanoTime();
        }
    }

    void arm() { armed = true; }

    void armEcho() {
        // Feed 240 ms at normal cadence before moving the microphone queue cursor.
        leadFrames = 24;
        armed = true;
    }

    long supply(ByteBuffer buffer, int format, int channels, int rate) {
        if (format != AudioFormat.ENCODING_PCM_16BIT || channels != 1
                || rate != WakeAudio.SAMPLE_RATE || buffer.capacity() != FRAME_BYTES) {
            wrongFormat = true;
            LockSupport.parkNanos(FRAME_NS);
            return 0;
        }
        buffer.clear();
        if (replay != null && !closed) { replay.read(buffer); return 0; }
        if (!closed && armed && live != null) {
            if (leadSent < leadFrames) {
                waitUntil(System.nanoTime() + FRAME_NS);
                buffer.put(silence);
                leadSent++;
                return 0;
            }
            long submitted = live.supply(buffer);
            if (submitted != 0) {
                if (clipFrames == 0) firstInputNs = submitted;
                clipFrames++;
                lastInputNs = submitted;
            } else {
                if (firstInputNs == 0) beforeClipFrames++;
                if (firstCallbackNs == 0) firstCallbackNs = System.nanoTime();
            }
            return 0;
        }
        if (!closed && armed && clip != null && clipFrames < clip.length / FRAME_BYTES) {
            if (clipFrames == 0) firstInputNs = System.nanoTime();
            long due = speed == 0 ? firstInputNs : firstInputNs + clipFrames * FRAME_NS / speed;
            waitUntil(due);
            if (!closed) {
                buffer.put(clip, clipFrames * FRAME_BYTES, FRAME_BYTES);
                clipFrames++;
                lastInputNs = System.nanoTime();
                return 0;
            }
        }
        waitUntil(System.nanoTime() + FRAME_NS);
        if (firstInputNs == 0) beforeClipFrames++;
        if (firstCallbackNs == 0) firstCallbackNs = System.nanoTime();
        buffer.put(silence);
        return 0;
    }

    private void waitUntil(long due) {
        long remaining;
        while (!closed && (remaining = due - System.nanoTime()) > 0) LockSupport.parkNanos(remaining);
    }

    synchronized void playback(byte[] pcm, int rate, int channels) {
        if(timingJournal!=null && !closed)measureOutput(pcm);
        LiveRelay timer=monitor;
        if(timer!=null)timer.playback(pcm);
        if (replay != null && !closed) { replay.decoded(pcm, rate, channels, System.nanoTime()); return; }
        if (closed || firstInputNs == 0) return;
        if (firstReplyNs == 0 || contextAt != 0) {
            int active = 0;
            for (int i = 0; i + 1 < pcm.length; i += 2) {
                int sample = (short) ((pcm[i] & 255) | (pcm[i + 1] << 8));
                if (Math.abs(sample) >= 512 && ++active >= 8) {
                    long now = System.nanoTime();
                    if (firstReplyNs == 0) firstReplyNs = now;
                    if (contextAt != 0) {
                        android.util.Log.i("MoonshotAlexa","AUDIO_AFTER_CONTEXT_MS=" + (now-contextAt)/1000000
                                + " SINCE_PRE_DELEGATION_ENERGY_MS=" + (speechEstimate==0?-1:(now-speechEstimate)/1000000));
                        contextAt = 0;
                    }
                    break;
                }
            }
        }
        if (!persistent() && firstReplyNs != 0 && answerAudioLength + pcm.length <= answerAudio.length) {
            playbackRate = rate;
            playbackChannels = channels;
            System.arraycopy(pcm, 0, answerAudio, answerAudioLength, pcm.length);
            answerAudioLength += pcm.length;
        }
    }

    void collectStats(Map<String, RTCStats> stats, boolean beforeInput) {
        for (RTCStats stream : stats.values()) {
            Map<String, Object> members = stream.getMembers();
            if (!"outbound-rtp".equals(stream.getType())
                    || !"audio".equals(members.getOrDefault("kind", members.get("mediaType")))) continue;
            JSONObject counters = json("packetsSent", members.get("packetsSent"),
                    "bytesSent", members.get("bytesSent"), "ssrc", members.get("ssrc"),
                    "statsCollectedNs", System.nanoTime());
            if (beforeInput) statsBeforeInput = counters;
            else statsAfterInput = counters;
            RTCStats format = stats.get(members.get("codecId"));
            if (format != null) {
                Map<String, Object> fields = format.getMembers();
                codec = json("mimeType", fields.get("mimeType"), "clockRate", fields.get("clockRate"),
                        "channels", fields.get("channels"), "payloadType", fields.get("payloadType"),
                        "sdpFmtpLine", fields.get("sdpFmtpLine"), "ssrc", members.get("ssrc"));
            }
            break;
        }
    }

    void transcript(String role, String text) {
        if (persistent()) return;
        if (text.isBlank() || firstInputNs == 0) return;
        if ("user".equals(role)) inputTranscript = appendTranscript(inputTranscript, text);
        else if ("assistant".equals(role)) {
            String joined = appendTranscript(answer, text);
            if (!joined.equals(answer)) {
                answer = joined;
                answerNs = System.nanoTime();
            }
        }
    }

    private String appendTranscript(String previous, String text) {
        String next = text.trim();
        if (live == null || previous.isBlank()) return next;
        if (normalize(previous).equals(normalize(next))) return previous;
        if (normalize(next).startsWith(normalize(previous) + " ")) return next;
        if (normalize(previous).endsWith(" " + normalize(next))) return previous;
        return previous + " " + next;
    }

    boolean replyComplete() {
        boolean sentInput = live == null ? clipFrames == clip.length / FRAME_BYTES : live.replyCanFinish();
        return sentInput && firstReplyNs != 0 && answerNs != 0
                && System.nanoTime() - answerNs > 850_000_000L;
    }

    boolean correct() {
        return !expected.isBlank() && normalize(answer).equals(normalize(expected));
    }

    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{M}\\p{N}]+", " ").trim();
    }

    void closeFeed() {
        synchronized(this){endSegment();timingJournal=null;}
        closed = true;
        if (live != null) live.close();
    }

    synchronized void save(String status) {
        closeFeed();
        try {
            if (answerAudioLength > 0) {
                Files.write(new File(output, label() + "-reply.pcm").toPath(),
                        java.util.Arrays.copyOf(answerAudio, answerAudioLength));
            }
            JSONObject result = json(
                    "mode", label(), "status", status, "sha256", hash, "clipFrames", clipFrames,
                    "frameBytes", FRAME_BYTES, "sampleRate", WakeAudio.SAMPLE_RATE, "leadFrames", leadSent,
                    "firstCallbackNs", firstCallbackNs, "beforeClipFrames", beforeClipFrames,
                    "firstInputNs", firstInputNs, "lastInputNs", lastInputNs,
                    "firstReplyNs", firstReplyNs, "answerNs", answerNs,
                    "correct", correct(), "answer", answer, "inputTranscript", inputTranscript,
                    "statsBeforeInput", statsBeforeInput, "statsAfterInput", statsAfterInput,
                    "replyRate", playbackRate,
                    "replyChannels", playbackChannels, "traceStarted", traceStarted,
                    "wrongFormat", wrongFormat, "codec", codec);
            if (live != null) result.put("live", live.result(firstReplyNs));
            byte[] summary = result.toString(2).getBytes(StandardCharsets.UTF_8);
            Files.write(new File(output, label() + ".json").toPath(), summary);
        } catch (IOException | org.json.JSONException error) {
            android.util.Log.w("MoonshotRtpDiagnostic", "Could not save trial measurements");
        }
    }
}
