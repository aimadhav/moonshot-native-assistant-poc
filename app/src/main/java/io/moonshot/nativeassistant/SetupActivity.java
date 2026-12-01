package io.moonshot.nativeassistant;

import android.Manifest;
import android.app.Activity;
import android.app.role.RoleManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import java.io.IOException;
import java.nio.file.Files;

public final class SetupActivity extends Activity {
    private static final int IMPORT_PHOENIX = 20;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Spinner models;
    private EditText threshold;
    private TextView status;
    private TextView log;
    private AudioTrack replay;
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            update();
            main.postDelayed(this, 1500);
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int inset = (int) (18 * getResources().getDisplayMetrics().density);
        content.setPadding(inset, inset, inset, inset);
        scroll.addView(content);
        setContentView(scroll);
        if ("io.moonshot.nativeassistant.hardwaretrial".equals(getPackageName())) {
            configureHardwareTrial(content);
            return;
        }
        status = new TextView(this);
        content.addView(status);
        button(content, "Select default assistant", this::requestAssistantRole);
        button(content, "Grant microphone and notification permissions",
            () -> requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO,
                Manifest.permission.POST_NOTIFICATIONS}, 10));

        models = new Spinner(this);
        models.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, Models.values()));
        content.addView(models);
        threshold = new EditText(this);
        threshold.setHint("Detection threshold (0.01–0.99)");
        threshold.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        content.addView(threshold);
        models.setSelection(getPreferences(MODE_PRIVATE).getInt("selected", 0));
        models.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> adapter, View view, int index, long id) {
                Models selected = Models.values()[index];
                threshold.setText(Float.toString(getPreferences(MODE_PRIVATE)
                    .getFloat(selected.name(), selected.defaultThreshold)));
            }
            @Override public void onNothingSelected(AdapterView<?> adapter) {}
        });
        button(content, "Save model and threshold", this::save);
        button(content, "Import Hey Phoenix .tflite", () -> startActivityForResult(
            new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*"), IMPORT_PHOENIX));
        button(content, "Start listening", () -> {
            if (AssistantService.active == null) {
                Diagnostics.log("Select Moonshot as the default assistant first");
            } else if (save()) {
                AssistantService.active.arm((Models) models.getSelectedItem(),
                    Float.parseFloat(threshold.getText().toString()));
            }
        });
        button(content, "Stop listening", () -> {
            if (AssistantService.active != null) AssistantService.active.disarm();
        });
        button(content, "Replay last captured phrase", this::replayLast);
        button(content, "Copy diagnostics", () -> getSystemService(ClipboardManager.class)
            .setPrimaryClip(ClipData.newPlainText("Moonshot diagnostics", Diagnostics.report())));
        log = new TextView(this);
        content.addView(log);
        content.setOnApplyWindowInsetsListener((view, insets) -> {
            var edges = insets.getInsets(android.view.WindowInsets.Type.systemBars());
            view.setPadding(inset + edges.left, inset + edges.top, inset + edges.right, inset + edges.bottom);
            return insets;
        });
    }

    private void configureHardwareTrial(LinearLayout content) {
        TextView message = new TextView(this);
        message.setText("Phoenix hardware trial\nUse the temporary wake word while the phone is locked.");
        content.addView(message);
        Button stop = new Button(this);
        stop.setText("Stop hardware listening");
        stop.setOnClickListener(view -> {
            sendBroadcast(new Intent("io.moonshot.intent.STOP_HARDWARE_WAKE").setPackage("io.moonshot.dspprobe"));
            message.setText("Stop requested");
        });
        content.addView(stop);
        Button defaults = new Button(this);
        defaults.setText("Android default apps");
        defaults.setOnClickListener(view -> startActivity(new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)));
        content.addView(defaults);
    }

    private void button(LinearLayout parent, String label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(v -> { action.run(); update(); });
        parent.addView(button);
    }

    private void update() {
        if (status == null) return;
        AssistantService service = AssistantService.active;
        status.setText((service == null ? "Moonshot is not the default assistant"
            : service.armed() ? "Listening • Stop before changing model"
            : "Default assistant • Listening stopped")
            + "\nHey Phoenix " + (Models.phoenixFile(this).isFile() ? "imported" : "requires a model import"));
        log.setText(Diagnostics.report());
    }

    private void requestAssistantRole() {
        try {
            var roles = getSystemService(RoleManager.class);
            if (roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
                startActivityForResult(roles.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT), 11);
            } else {
                startActivity(new Intent(Settings.ACTION_VOICE_INPUT_SETTINGS));
            }
        } catch (RuntimeException error) {
            Diagnostics.log("Assistant role screen failed " + error);
        }
    }

    private boolean save() {
        if (AssistantService.active != null && AssistantService.active.armed()) {
            Diagnostics.log("Stop listening before applying settings");
            return false;
        }
        try {
            float value = Float.parseFloat(threshold.getText().toString());
            if (!Float.isFinite(value) || value < 0.01f || value > 0.99f) throw new NumberFormatException();
            Models model = (Models) models.getSelectedItem();
            getPreferences(MODE_PRIVATE).edit().putInt("selected", model.ordinal())
                .putFloat(model.name(), value).apply();
            Diagnostics.log("Saved " + model + " cutoff=" + value);
            return true;
        } catch (NumberFormatException error) {
            threshold.setError("Enter a number from 0.01 to 0.99");
            return false;
        }
    }

    @Override protected void onActivityResult(int requestCode, int result, Intent data) {
        super.onActivityResult(requestCode, result, data);
        if (requestCode != IMPORT_PHOENIX || result != RESULT_OK || data == null || data.getData() == null) return;
        try (var input = getContentResolver().openInputStream(data.getData())) {
            if (input == null) throw new IOException("Could not read the selected file");
            byte[] bytes = input.readNBytes(128 * 1024);
            Models.checkPhoenix(bytes);
            // Validate actual TensorFlow Lite initialization before saving the file.
            try (var detector = new io.homeassistant.companion.android.microwakeword.MicroWakeWord(
                    bytes, 10, Models.PHOENIX.defaultThreshold, 5)) {
                detector.process(new short[160]);
            }
            Files.write(Models.phoenixFile(this).toPath(), bytes);
            Diagnostics.log("Hey Phoenix import passed SHA-256 and native 16kHz initialization");
        } catch (Exception | LinkageError error) {
            Diagnostics.log("Phoenix import failed " + error);
        }
        update();
    }

    private void replayLast() {
        var service = AssistantService.active;
        short[] samples = service == null ? null : service.lastClip();
        if (samples == null) {
            Diagnostics.log("No captured phrase in memory");
            return;
        }
        releaseReplay();
        try {
            replay = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(WakeCapture.RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.length * 2).build();
            if (replay.write(samples, 0, samples.length) != samples.length) {
                throw new IllegalStateException("AudioTrack did not accept the full capture");
            }
            replay.setNotificationMarkerPosition(samples.length);
            replay.setPlaybackPositionUpdateListener(new AudioTrack.OnPlaybackPositionUpdateListener() {
                @Override public void onMarkerReached(AudioTrack track) { if (track == replay) releaseReplay(); }
                @Override public void onPeriodicNotification(AudioTrack track) {}
            });
            replay.play();
            Diagnostics.log("Manual replay started (wake-word detection may hear the recording)");
        } catch (RuntimeException error) {
            Diagnostics.log("Manual replay failed " + error);
            releaseReplay();
        }
    }

    private void releaseReplay() {
        if (replay == null) return;
        replay.release();
        replay = null;
    }

    @Override protected void onResume() { super.onResume(); if (status != null) refresh.run(); }
    @Override protected void onPause() {
        main.removeCallbacks(refresh);
        releaseReplay();
        super.onPause();
    }
}
