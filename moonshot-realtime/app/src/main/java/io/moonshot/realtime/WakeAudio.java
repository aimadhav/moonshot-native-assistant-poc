package io.moonshot.realtime;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;

final class WakeAudio {
    static final int SAMPLE_RATE = 48_000;
    private static final int MAX_BYTES = SAMPLE_RATE * 2 * 12;
    private static final int MIN_SPEECH_LEVEL = 300;
    private static final int PAD_BYTES = SAMPLE_RATE * 2 / 8;
    private final CompletableFuture<byte[]> captured = new CompletableFuture<>();
    private volatile boolean stopping;

    WakeAudio(long wakeTime, Runnable onFirstFrame) {
        new Thread(() -> capture(wakeTime, onFirstFrame), "moonshot-wake-mic").start();
    }

    CompletableFuture<byte[]> finish() {
        stopping = true;
        return captured;
    }

    private void capture(long wakeTime, Runnable onFirstFrame) {
        int channel = AudioFormat.CHANNEL_IN_MONO;
        int encoding = AudioFormat.ENCODING_PCM_16BIT;
        int minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, encoding);
        if (minimum <= 0 || stopping) {
            captured.complete(new byte[0]);
            return;
        }

        AudioRecord recorder = null;
        byte[] buffer = new byte[MAX_BYTES];
        byte[] frame = new byte[SAMPLE_RATE / 100 * 2];
        int used = 0;
        int firstSpeech = -1;
        int lastSpeech = 0;
        long lastSpeechMs = 0;
        boolean measured = false;
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            recorder = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(SAMPLE_RATE)
                            .setEncoding(encoding).setChannelMask(channel).build())
                    .setBufferSizeInBytes(Math.max(minimum, frame.length * 4))
                    .build();
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED || stopping) return;
            recorder.startRecording();
            while (!stopping && used + frame.length <= buffer.length) {
                int count = recorder.read(frame, 0, frame.length, AudioRecord.READ_NON_BLOCKING);
                if (count < 0) break;
                if (count == 0) {
                    SystemClock.sleep(4);
                    continue;
                }
                if (!measured) {
                    measured = true;
                    Log.i("MoonshotAlexa", "MIC_FIRST_FRAME_MS=" + (SystemClock.elapsedRealtime() - wakeTime));
                    onFirstFrame.run();
                }
                if (containsSpeech(frame, count)) {
                    if (firstSpeech < 0) firstSpeech = used;
                    lastSpeech = used + count;
                    lastSpeechMs = SystemClock.elapsedRealtime();
                }
                System.arraycopy(frame, 0, buffer, used, count);
                used += count;
            }
        } catch (RuntimeException ignored) {
            Log.i("MoonshotAlexa", "MIC_PREROLL_UNAVAILABLE");
        } finally {
            if (recorder != null) {
                try {
                    if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) recorder.stop();
                } catch (RuntimeException ignored) {
                } finally {
                    recorder.release();
                }
            }
            int from = Math.max(0, firstSpeech - PAD_BYTES);
            int to = Math.min(used, lastSpeech + PAD_BYTES);
            byte[] speech = firstSpeech < 0 ? new byte[0] : Arrays.copyOfRange(buffer, from, to);
            if (lastSpeechMs > 0) Log.i("MoonshotAlexa", "EARLY_VOICED_FRAME_MS=" + (lastSpeechMs - wakeTime));
            Arrays.fill(buffer, (byte) 0);
            Arrays.fill(frame, (byte) 0);
            captured.complete(speech);
        }
    }

    static boolean containsSpeech(byte[] pcm, int length) {
        for (int i = 0; i + 1 < length; i += 2) {
            int sample = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
            if (Math.abs(sample) >= MIN_SPEECH_LEVEL) return true;
        }
        return false;
    }
}
