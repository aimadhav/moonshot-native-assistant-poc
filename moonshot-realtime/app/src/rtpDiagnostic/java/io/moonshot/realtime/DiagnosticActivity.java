package io.moonshot.realtime;

import android.Manifest;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.util.AtomicFile;
import android.view.WindowManager;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public final class DiagnosticActivity extends MainActivity {
    private static final int[] SPEEDS = {3, 4, 5, 6};
    private static final int RECORD_REQUEST = 17;
    private static final int LIVE_PERMISSION_REQUEST = 18;
    private static final int WAKE_NOTIFICATION_REQUEST = 19;
    private static final int[] LIVE_DELAYS = {1000, 2000, 3000, 0};
    private static final String[] CLIP_NAMES = {"Marigold", "Tiger", "Sentence"};
    private static final String[] CLIP_FILES = {
        "diagnostic-original.pcm", "diagnostic-tiger.pcm", "diagnostic-sentence.pcm"
    };
    private static final String[] EXPECTED_REPLIES = {
        "marigold", "tiger", "Bright red birds cross the quiet lake"
    };
    private static final int SENTENCE = 2;
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView progress;
    private Spinner clipSelect;
    private EditText expected;
    private Button record;
    private Button run;
    private Button stop;
    private Button liveButton;
    private Button compareAll;
    private Spinner liveDelay;
    private EditText liveExpected;
    private TextView liveStatus;
    private byte[] clip;
    private String hash;
    private String answer;
    private File output;
    private File batchOutput;
    private int batchClip = -1;
    private RtpDiagnostic active;
    private int index;
    private boolean recording;
    private boolean running;

    @Override protected String screenTitle() { return "Moonshot RTP Diagnostic"; }

    @Override protected boolean addDiagnosticControls(LinearLayout root) {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        addLiveControls(root);
        root.addView(text("Choose a clip. For a sentence, say “Repeat exactly,” followed by the expected words.", 16));
        clipSelect = new Spinner(this);
        var clips = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, CLIP_NAMES);
        clips.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        clipSelect.setAdapter(clips);
        root.addView(clipSelect);
        record = button(root, "Record 4.5 seconds", this::recordClip);
        expected = new EditText(this);
        expected.setHint("Expected spoken reply");
        expected.setSingleLine(true);
        root.addView(expected);
        run = button(root, "Compare selected clip at 3×–6×", () -> startSuite(false));
        compareAll = button(root, "Compare all saved clips at 3×–6×", () -> startSuite(true));
        stop = button(root, "Stop diagnostic", () -> {
            running = false;
            if (conversation != null && (active != null || conversation.alexaCallActive())) {
                conversation.stopConversation();
            }
            active = null;
            if (batchClip >= 0) loadClip(clipSelect.getSelectedItemPosition());
            batchClip = -1;
            progress.append("\nStopped.");
            updateButtons();
        });
        progress = text("No recording yet.", 15);
        root.addView(progress);
        clipSelect.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                loadClip(position);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        clipSelect.setSelection(SENTENCE);
        loadClip(SENTENCE);
        return true;
    }

    @Override protected void onResume() {
        super.onResume();
        if (getResources().getBoolean(R.bool.diagnostic_cold_wake)
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !getPreferences(MODE_PRIVATE).getBoolean("askedWakeNotifications", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("askedWakeNotifications", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, WAKE_NOTIFICATION_REQUEST);
        }
    }

    private void addLiveControls(LinearLayout root) {
        root.addView(text("Live backlog test", 20));
        liveDelay = new Spinner(this);
        var modes = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item,
                new String[]{"Simulate 1 second", "Simulate 2 seconds", "Simulate 3 seconds", "Actual cold start"});
        modes.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        liveDelay.setAdapter(modes);
        root.addView(liveDelay);
        liveExpected = new EditText(this);
        liveExpected.setHint("Expected sentence (optional)");
        liveExpected.setSingleLine(true);
        root.addView(liveExpected);
        liveButton = button(root, "Prepare live trial", this::handleLiveButton);
        liveStatus = text("", 16);
        root.addView(liveStatus);
        liveDelay.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (record != null) updateButtons();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private void handleLiveButton() {
        if (conversation == null) return;
        if (active != null && active.live() != null
                && conversation.getSessionState() == ConversationService.SessionState.LIVE) {
            conversation.startDiagnosticCapture();
            updateButtons();
            return;
        }
        if (running || recording) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, LIVE_PERMISSION_REQUEST);
            return;
        }
        output = makeRunDirectory();
        if (output == null) return;
        int delay = LIVE_DELAYS[liveDelay.getSelectedItemPosition()];
        var source = new LiveDiagnosticAudio(delay, new File(getNoBackupFilesDir(), output.getName() + "-live.pcm"));
        active = new RtpDiagnostic(liveExpected.getText().toString().trim(), output, source);
        running = true;
        liveStatus.setText(delay == 0 ? "Opening microphone and cold connection…" : "Preparing connection…");
        if (!conversation.startDiagnostic(active)) {
            liveStatus.setText("Could not start the live trial.");
            active = null;
            running = false;
        }
        updateButtons();
    }

    private void loadClip(int position) {
        clip = null;
        hash = null;
        expected.setText(EXPECTED_REPLIES[position]);
        progress.setText("No " + CLIP_NAMES[position] + " recording yet.");
        AtomicFile stored = clipFile(position);
        try {
            byte[] original = stored.readFully();
            if (original.length == RtpDiagnostic.CLIP_BYTES) {
                clip = original;
                hash = sha256(clip);
                progress.setText(CLIP_NAMES[position] + " recording ready · 4.5 s");
            }
        } catch (IOException absent) {
            // There is no reusable clip on first launch.
        }
        updateButtons();
    }

    private AtomicFile clipFile(int position) {
        return new AtomicFile(new File(getNoBackupFilesDir(), CLIP_FILES[position]));
    }

    private void recordClip() {
        if (recording || running) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, RECORD_REQUEST);
            return;
        }
        recording = true;
        int position = clipSelect.getSelectedItemPosition();
        progress.setText("Recording…");
        updateButtons();
        new Thread(() -> {
            byte[] original;
            String error = null;
            try {
                original = capture();
                persist(clipFile(position), original);
            } catch (IOException | RuntimeException failure) {
                original = null;
                error = failure.getMessage();
            }
            byte[] result = original;
            String failure = error;
            main.post(() -> {
                if (isDestroyed()) return;
                recording = false;
                if (result != null) {
                    clip = result;
                    hash = sha256(result);
                    progress.setText("Saved recording ready · 4.5 s · SHA-256 " + hash.substring(0, 12));
                } else {
                    progress.setText("Recording failed. " + (failure == null ? "" : failure));
                }
                updateButtons();
            });
        }, "record-diagnostic-clip").start();
    }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] grants) {
        super.onRequestPermissionsResult(request, names, grants);
        if (request == RECORD_REQUEST && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) recordClip();
        if (request == LIVE_PERMISSION_REQUEST && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) handleLiveButton();
    }

    private static byte[] capture() throws IOException {
        int rate = WakeAudio.SAMPLE_RATE;
        int channel = AudioFormat.CHANNEL_IN_MONO;
        int format = AudioFormat.ENCODING_PCM_16BIT;
        int min = AudioRecord.getMinBufferSize(rate, channel, format);
        if (min <= 0) throw new IOException("48 kHz mono PCM is unavailable.");
        AudioRecord input = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setEncoding(format)
                        .setChannelMask(channel).build())
                .setBufferSizeInBytes(Math.max(min, RtpDiagnostic.FRAME_BYTES * 4)).build();
        try {
            if (input.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("Microphone unavailable.");
            byte[] pcm = new byte[RtpDiagnostic.CLIP_BYTES];
            input.startRecording();
            for (int offset = 0; offset < pcm.length; ) {
                int count = input.read(pcm, offset, Math.min(RtpDiagnostic.FRAME_BYTES, pcm.length - offset),
                        AudioRecord.READ_BLOCKING);
                if (count <= 0) throw new IOException("AudioRecord returned " + count);
                offset += count;
            }
            input.stop();
            return pcm;
        } finally {
            input.release();
        }
    }

    private static void persist(AtomicFile file, byte[] pcm) throws IOException {
        FileOutputStream stream = file.startWrite();
        try {
            stream.write(pcm);
            file.finishWrite(stream);
        } catch (IOException error) {
            file.failWrite(stream);
            throw error;
        }
    }

    private File makeRunDirectory() {
        File directory = getExternalFilesDir("rtp");
        File runDirectory = directory == null ? null : new File(directory, Long.toString(System.currentTimeMillis()));
        if (runDirectory == null || !runDirectory.mkdirs()) {
            progress.setText("Could not create the trial results directory.");
            return null;
        }
        return runDirectory;
    }

    private void startSuite(boolean allClips) {
        if (running || clip == null || conversation == null) return;
        answer = expected.getText().toString().trim();
        if (!answer.matches(".*[\\p{L}\\p{N}].*")) {
            expected.setError("Enter the exact reply you expect to hear");
            return;
        }
        output = makeRunDirectory();
        if (output == null) return;
        index = 0;
        running = true;
        progress.setText("Sending the same recording at each rate.");
        if (allClips) {
            batchOutput = output;
            batchClip = -1;
            nextBatchClip();
        } else startTrial();
    }

    private void nextBatchClip() {
        while (++batchClip < CLIP_NAMES.length) {
            try {
                byte[] saved = clipFile(batchClip).readFully();
                if (saved.length != RtpDiagnostic.CLIP_BYTES) continue;
                output = new File(batchOutput, CLIP_NAMES[batchClip]);
                if (!output.mkdir()) break;
                clip = saved;
                hash = sha256(saved);
                answer = EXPECTED_REPLIES[batchClip];
                index = 0;
                progress.append("\n" + CLIP_NAMES[batchClip]);
                startTrial();
                return;
            } catch (IOException absent) {
                // A slot may be empty. Compare the remaining saved clips.
            }
        }
        running = false;
        batchClip = -1;
        loadClip(clipSelect.getSelectedItemPosition());
        progress.setText("Saved-clip comparison finished. Results are ready.");
    }

    private void startTrial() {
        if (!running || conversation == null || isDestroyed()) return;
        active = new RtpDiagnostic(clip, hash, answer, output, SPEEDS[index]);
        if (!conversation.startDiagnostic(active)) {
            progress.append("\nCould not start " + active.label() + ".");
            active = null;
            running = false;
        } else {
            progress.append("\n" + active.label() + " running…");
        }
        updateButtons();
    }

    @Override protected void renderDiagnostic(ConversationService service) {
        updateButtons();
        if (running && active != null && active.live() != null && !service.status().equals("Live")) {
            liveStatus.setText(service.status());
        }
        if (!running || active == null || service.getSessionState() != ConversationService.SessionState.IDLE) return;
        File summary = new File(output, active.label() + ".json");
        if (!summary.isFile()) return;
        try {
            JSONObject result = new JSONObject(new String(Files.readAllBytes(summary.toPath()), StandardCharsets.UTF_8));
            boolean correct = result.optBoolean("correct") && result.optLong("firstReplyNs") > 0;
            String reply = result.optString("answer");
            if (active.live() != null) {
                running = false;
                active = null;
                liveStatus.setText(reply.isBlank() ? result.optString("status") : "Reply “" + reply + "”");
                updateButtons();
                return;
            }
            progress.append(" " + (reply.isBlank() ? result.optString("status")
                    : "“" + reply + "”" + (correct ? " (exact match)" : " (different words)")));
            active = null;
            if (++index == SPEEDS.length) {
                if (batchClip >= 0) main.postDelayed(this::nextBatchClip, 900);
                else {
                    running = false;
                    progress.append("\nAll rates finished. Results are ready.");
                }
            } else {
                main.postDelayed(this::startTrial, 900);
            }
        } catch (IOException | org.json.JSONException error) {
            running = false;
            active = null;
            progress.append("\nCould not read the trial result.");
        }
        updateButtons();
    }

    private void updateButtons() {
        boolean idle = conversation != null && conversation.getSessionState() == ConversationService.SessionState.IDLE;
        record.setEnabled(idle && !recording && !running);
        run.setEnabled(idle && conversation.signedIn() && !recording && !running && clip != null);
        compareAll.setEnabled(idle && conversation.signedIn() && !recording && !running && clip != null);
        expected.setEnabled(!running && !recording);
        clipSelect.setEnabled(!running && !recording);
        boolean alexaLive = conversation != null && conversation.alexaCallActive();
        stop.setText(alexaLive ? "End Alexa call" : "Stop diagnostic");
        stop.setEnabled(running || alexaLive);
        boolean liveReady = running && active != null && active.live() != null
                && conversation != null && conversation.getSessionState() == ConversationService.SessionState.LIVE
                && !active.live().captureStarted();
        boolean cold = LIVE_DELAYS[Math.max(0, liveDelay.getSelectedItemPosition())] == 0;
        liveButton.setEnabled(liveReady || idle && conversation.signedIn() && !recording && !running);
        liveButton.setText(liveReady ? "Record live now" : cold ? "Start cold and record" : "Prepare live trial");
        liveDelay.setEnabled(!running && !recording);
        liveExpected.setEnabled(!running && !recording);
    }

    @Override public void onDestroy() {
        running = false;
        main.removeCallbacksAndMessages(null);
        if (active != null && conversation != null) conversation.stopConversation();
        super.onDestroy();
    }

    private static String sha256(byte[] pcm) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(pcm);
            var encoded = new StringBuilder(digest.length * 2);
            for (byte value : digest) encoded.append(Character.forDigit((value & 255) >>> 4, 16))
                    .append(Character.forDigit(value & 15, 16));
            return encoded.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
