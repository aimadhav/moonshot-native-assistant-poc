package io.moonshot.realtime;

import android.content.Context;
import android.media.AudioFormat;
import android.os.Handler;
import android.os.SystemClock;
import livekit.org.webrtc.*;
import livekit.org.webrtc.audio.JavaAudioDeviceModule;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicLong;

final class RtcCall implements AutoCloseable {
    private static boolean initialized;
    private final Handler main;
    private final Consumer<String> onOffer;
    private final Consumer<String> onState;
    private final AtomicLong speechEndedAt = new AtomicLong();
    private final AtomicLong firstWakeReply = new AtomicLong();
    private final AtomicLong lastVoiceActivity = new AtomicLong();
    private final boolean hardwareWake;
    private final Consumer<Long> onAudioLatency;
    private final Consumer<String> onUserTranscript;
    private final Consumer<String> onUserDelta;
    volatile Consumer<String> probeEvent;
    volatile Consumer<JSONObject> relayEvents;
    volatile Consumer<JSONObject> journalEvents;
    private PeerConnectionFactory factory;
    private PeerConnection peer;
    private final RtpDiagnostic diagnostic;
    private AudioSource source;
    private AudioTrack track;
    private DataChannel events;
    private boolean localSet;
    private boolean offerSent;
    private boolean closed;
    private byte[] bufferedInput;
    private int bufferedOffset;
    private boolean replayEnabled;
    private final ArrayDeque<byte[]> incomingDuringReplay = new ArrayDeque<>();

    RtcCall(Context context, Handler main, Consumer<String> onOffer, Consumer<String> onState,
             Consumer<Long> onAudioLatency, long wakeTime, RtpDiagnostic diagnostic,
             Consumer<String> onUserTranscript, Consumer<String> onUserDelta) {
        this.main = main;
        this.onOffer = onOffer;
        this.onState = onState;
        this.onAudioLatency = onAudioLatency;
        this.onUserTranscript = onUserTranscript;
        this.onUserDelta = onUserDelta;
        this.diagnostic = diagnostic;
        hardwareWake = wakeTime > 0;
        firstWakeReply.set(wakeTime);
        if (!initialized) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context)
                    .createInitializationOptions());
            initialized = true;
        }
        JavaAudioDeviceModule audio = JavaAudioDeviceModule.builder(context)
                .setInputSampleRate(WakeAudio.SAMPLE_RATE)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .setAudioBufferCallback(diagnostic == null ? this::prependWakeAudio
                        : (buffer, format, channels, rate, count, timestamp) ->
                                diagnostic.supply(buffer, format, channels, rate))
                .setPlaybackSamplesReadyCallback(samples -> {
                    if (diagnostic == null) measurePlayback(samples.getData());
                    else diagnostic.playback(samples.getData(), samples.getSampleRate(), samples.getChannelCount());
                })
                .createAudioDeviceModule();
        try {
            if (diagnostic != null) audio.setAudioRecordEnabled(false);
            factory = PeerConnectionFactory.builder().setAudioDeviceModule(audio).createPeerConnectionFactory();
        } finally {
            audio.release();
        }
    }

    void start() {
        var config = new PeerConnection.RTCConfiguration(List.of());
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        peer = factory.createPeerConnection(config, new PeerConnection.Observer() {
            @Override public void onConnectionChange(PeerConnection.PeerConnectionState state) {
                main.post(() -> { if (!closed) onState.accept(state.name()); });
            }
            @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) main.post(RtcCall.this::sendOffer);
            }
            @Override public void onSignalingChange(PeerConnection.SignalingState state) {}
            @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {}
            @Override public void onIceConnectionReceivingChange(boolean receiving) {}
            @Override public void onIceCandidate(IceCandidate candidate) {}
            @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
            @Override public void onAddStream(MediaStream stream) {}
            @Override public void onRemoveStream(MediaStream stream) {}
            @Override public void onDataChannel(DataChannel channel) {}
            @Override public void onRenegotiationNeeded() {}
        });
        if (peer == null) throw new IllegalStateException("Could not create WebRTC peer");
        if (diagnostic != null) diagnostic.startPacketTrace(peer);
        source = factory.createAudioSource(new MediaConstraints());
        track = factory.createAudioTrack("moonshot-mic", source);
        track.setEnabled(false);
        peer.addTrack(track, List.of("moonshot-voice"));
        events = peer.createDataChannel("oai-events", new DataChannel.Init());
        events.registerObserver(new DataChannel.Observer() {
            @Override public void onBufferedAmountChange(long previousAmount) {}
            @Override public void onStateChange() {}
            @Override public void onMessage(DataChannel.Buffer buffer) {
                if (buffer.binary || buffer.data.remaining() > 65_536) return;
                byte[] bytes = new byte[buffer.data.remaining()];
                buffer.data.get(bytes);
                try {
                    JSONObject event = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
                    Consumer<JSONObject> capture=journalEvents;
                    if(capture!=null)capture.accept(event);
                    String type = event.optString("type");
                    Consumer<JSONObject> relay = relayEvents;
                    if (relay != null && (type.equals("input_transcript.added") || type.equals("turn.done")
                            || type.equals("delegation.created") || type.endsWith(".context.appended"))) relay.accept(event);
                    Consumer<String> observer = probeEvent;
                    if (observer != null && (type.equals("delegation.created") || type.equals("delegation.context.appended")))
                        observer.accept(type);
                    if ("input_audio_buffer.speech_stopped".equals(type)) {
                        speechEndedAt.set(SystemClock.elapsedRealtime());
                    } else if ("input_audio_buffer.speech_started".equals(type)) {
                        speechEndedAt.set(0);
                    } else if (diagnostic != null && diagnostic.persistent()) {
                        if ("delegation.created".equals(type) || "delegation.context.appended".equals(type)) {
                            android.util.Log.i("MoonshotAlexa", type);
                        }
                        JSONObject turn = event.optJSONObject("turn");
                        JSONObject item = event.optJSONObject("item");
                        if ("input_transcript.added".equals(type) && item != null) {
                            String part = item.optString("text");
                            if (!part.isEmpty()) main.post(() -> { if (!closed) onUserDelta.accept(part); });
                        }
                        String text = "";
                        if ("turn.done".equals(type) && turn != null && "user".equals(turn.optString("role"))) {
                            text = turn.optString("transcript");
                        } else if ("conversation.item.input_audio_transcription.completed".equals(type)) {
                            text = event.optString("transcript");
                        }
                        if (!text.isBlank()) {
                            String transcript = text;
                            main.post(() -> { if (!closed) onUserTranscript.accept(transcript); });
                        }
                    }
                } catch (org.json.JSONException ignored) {}
            }
        });
        peer.createOffer(new SdpCallback() {
            @Override public void onCreateSuccess(SessionDescription sdp) {
                main.post(() -> {
                    if (closed) return;
                    peer.setLocalDescription(new SdpCallback() {
                        @Override public void onSetSuccess() {
                            main.post(() -> { localSet = true; sendOffer(); });
                        }
                    }, sdp);
                });
            }
        }, new MediaConstraints());
        main.postDelayed(() -> {
            if (!closed && !offerSent) onState.accept("ICE_TIMEOUT");
        }, 8_000);
    }

    private void sendOffer() {
        if (closed || !localSet || offerSent || peer.iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) return;
        offerSent = true;
        onOffer.accept(peer.getLocalDescription().description);
    }

    void answer(String sdp, byte[] earlySpeech) {
        if (closed) return;
        synchronized (incomingDuringReplay) {
            bufferedInput = earlySpeech.length == 0 ? null : earlySpeech;
        }
        peer.setRemoteDescription(new SdpCallback() {}, new SessionDescription(SessionDescription.Type.ANSWER, sdp));
    }

    private long prependWakeAudio(ByteBuffer audio, int format, int channels, int rate, int count, long timestamp) {
        if (hardwareWake && format == AudioFormat.ENCODING_PCM_16BIT && count <= audio.limit()) {
            int peaks = 0;
            for (int i = 0; i + 1 < count; i += 2) {
                int sample = (short) ((audio.get(i) & 0xff) | (audio.get(i + 1) << 8));
                if (Math.abs(sample) >= 512 && ++peaks >= 8) {
                    lastVoiceActivity.set(SystemClock.elapsedRealtime());
                    break;
                }
            }
        }
        synchronized (incomingDuringReplay) {
            if (!replayEnabled || bufferedInput == null || count <= 0 || count > audio.capacity() || channels != 1
                    || rate != WakeAudio.SAMPLE_RATE || format != AudioFormat.ENCODING_PCM_16BIT) return timestamp;
            ByteBuffer original = audio.duplicate();
            original.clear();
            byte[] current = new byte[count];
            original.get(current);
            if (WakeAudio.containsSpeech(current, count) && incomingDuringReplay.size() < 1_200) {
                incomingDuringReplay.addLast(current);
            }
            ByteBuffer output = audio.duplicate();
            output.clear();
            int remaining = count;
            while (remaining > 0 && bufferedInput != null) {
                int copied = Math.min(remaining, bufferedInput.length - bufferedOffset);
                output.put(bufferedInput, bufferedOffset, copied);
                bufferedOffset += copied;
                remaining -= copied;
                if (bufferedOffset == bufferedInput.length) {
                    Arrays.fill(bufferedInput, (byte) 0);
                    bufferedInput = incomingDuringReplay.pollFirst();
                    bufferedOffset = 0;
                }
            }
            while (remaining-- > 0) output.put((byte) 0);
            return timestamp;
        }
    }

    boolean disconnected() {
        return !closed && peer.connectionState() == PeerConnection.PeerConnectionState.DISCONNECTED;
    }

    void enableMicrophone() {
        if (closed) return;
        track.setEnabled(true);
        lastVoiceActivity.set(SystemClock.elapsedRealtime());
        synchronized (incomingDuringReplay) {
            replayEnabled = true;
        }
    }

    boolean audioIdleFor(long millis) {
        return SystemClock.elapsedRealtime() - lastVoiceActivity.get() >= millis;
    }

    void diagnosticStats(boolean beforeInput, Runnable complete) {
        peer.getStats(report -> {
            diagnostic.collectStats(report.getStatsMap(), beforeInput);
            main.post(complete);
        });
    }

    private void measurePlayback(byte[] pcm) {
        long stopped = speechEndedAt.get();
        long wake = firstWakeReply.get();
        if (!hardwareWake && stopped == 0 && wake == 0) return;
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int sample = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
            if (Math.abs(sample) < 256) continue;
            long now = SystemClock.elapsedRealtime();
            if (hardwareWake) lastVoiceActivity.set(now);
            if (wake > 0 && firstWakeReply.compareAndSet(wake, 0)) {
                android.util.Log.i("MoonshotAlexa", "FIRST_DECODED_AUDIO_MS=" + (now - wake));
            }
            if (stopped > 0 && speechEndedAt.compareAndSet(stopped, 0)) {
                long elapsed = now - stopped;
                main.post(() -> { if (!closed) onAudioLatency.accept(elapsed); });
            }
            return;
        }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (diagnostic != null) diagnostic.closeFeed();
        if (track != null) track.setEnabled(false);
        if (events != null) {
            events.unregisterObserver();
            events.dispose();
        }
        if (peer != null) {
            if (diagnostic != null && diagnostic.traceStarted()) peer.stopRtcEventLog();
            peer.dispose();
        }
        if (track != null) track.dispose();
        if (source != null) source.dispose();
        factory.dispose();
        synchronized (incomingDuringReplay) {
            if (bufferedInput != null) Arrays.fill(bufferedInput, (byte) 0);
            incomingDuringReplay.forEach(frame -> Arrays.fill(frame, (byte) 0));
            bufferedInput = null;
            incomingDuringReplay.clear();
        }
    }

    private abstract class SdpCallback implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription description) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String reason) { fail(); }
        @Override public void onSetFailure(String reason) { fail(); }
        private void fail() { main.post(() -> { if (!closed) onState.accept("SDP_FAILED"); }); }
    }
}

