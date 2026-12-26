package io.moonshot.realtime;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.view.WindowManager;
import android.widget.*;

import java.util.List;

public class MainActivity extends Activity {
    @Override protected void onActivityResult(int code,int result,Intent data){
        super.onActivityResult(code,result,data);
        if(code==RequestJournal.EXPORT&&result==RESULT_OK&&data!=null&&data.getData()!=null)
            RequestJournal.export(this,data.getData());
    }
    protected ConversationService conversation;
    private TextView status;
    private TextView diagnostics;
    private Button account;
    private Button check;
    private Button start;
    private Spinner voice;
    private List<String> shownVoices = List.of();
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            conversation = ((ConversationService.LocalBinder) binder).service();
            conversation.observe(MainActivity.this::render);
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            conversation = null;
            if (start != null) start.setEnabled(false);
            account.setEnabled(false);
            check.setEnabled(false);
        }
    };

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        var root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(38), dp(24), dp(24));
        root.setBackgroundColor(Color.rgb(244, 247, 244));
        var scroll = new ScrollView(this);
        scroll.addView(root);
        var title = text(screenTitle(), 30);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        root.addView(title);
        status = text("Starting App Server…", 17);
        status.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(status);
        account = button(root, "Sign in with ChatGPT", () -> {
            if (conversation.signedIn()) conversation.logout();
            else conversation.beginLogin(this::showDeviceLogin);
        });
        check = button(root, "Refresh account and usage", () -> {
            if (conversation.runtimeReady()) conversation.refreshAccount();
            else conversation.restartRuntime();
        });
        var label = text("Voice", 16);
        root.addView(label);
        voice = new Spinner(this);
        voice.setId(android.view.View.generateViewId());
        label.setLabelFor(voice.getId());
        root.addView(voice, new LinearLayout.LayoutParams(-1, dp(50)));
        if (!addDiagnosticControls(root)) start = button(root, "Start conversation", this::toggleConversation);
        if (hasAlexaTrialService()) {
            Button stopListening = button(root, "Stop Alexa listening", () -> {
                if (conversation.getSessionState() != ConversationService.SessionState.IDLE) {
                    conversation.stopConversation();
                }
                sendBroadcast(new Intent("io.moonshot.intent.STOP_HARDWARE_WAKE").setPackage(getPackageName()));
            });
            stopListening.setEnabled(true);
        }
        if (getResources().getBoolean(R.bool.fast_search) && getResources().getBoolean(R.bool.diagnostic_cold_wake)) {
            var prefs = getSharedPreferences("native_search", MODE_PRIVATE);
            Button mode = new Button(this);
            mode.setAllCaps(false);
            Runnable showMode = () -> mode.setText("Next Alexa call · " +
                    (prefs.getBoolean("warm_a", true) ? "A · Warm Luna + native updates" : "Baseline · FastSearch"));
            showMode.run();
            mode.setOnClickListener(v -> new AlertDialog.Builder(this)
                    .setTitle("Search for the next Alexa call")
                    .setSingleChoiceItems(new String[]{"Baseline · Native FastSearch", "A · Warm Luna + native updates"},
                            prefs.getBoolean("warm_a", true) ? 1 : 0, (dialog, which) -> {
                                prefs.edit().putBoolean("warm_a", which == 1).apply();
                                showMode.run();
                                dialog.dismiss();
                            }).show());
            root.addView(mode);
        }
        Button history=new Button(this);
        history.setText("View reasoning request log");
        history.setAllCaps(false);
        history.setOnClickListener(v->RequestJournal.show(this));
        root.addView(history);
        diagnostics = text("", 15);
        root.addView(diagnostics);
        setContentView(scroll);
        bindService(new Intent(this, ConversationService.class), connection, BIND_AUTO_CREATE);
    }

    private boolean hasAlexaTrialService() {
        try {
            getPackageManager().getServiceInfo(new ComponentName(getPackageName(), "io.moonshot.dspprobe.ProbeService"),
                    PackageManager.ComponentInfoFlags.of(0));
            return true;
        } catch (PackageManager.NameNotFoundException absent) {
            return false;
        }
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    protected String screenTitle() { return "Moonshot Realtime"; }
    protected boolean addDiagnosticControls(LinearLayout root) { return false; }
    protected void renderDiagnostic(ConversationService service) {}

    protected TextView text(String label, int size) {
        var text = new TextView(this);
        text.setText(label);
        text.setTextSize(size);
        text.setTextColor(Color.rgb(25, 46, 39));
        text.setPadding(0, dp(12), 0, dp(12));
        return text;
    }

    protected Button button(LinearLayout parent, String label, Runnable click) {
        var button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setEnabled(false);
        button.setOnClickListener(view -> { if (conversation != null) click.run(); });
        parent.addView(button, new LinearLayout.LayoutParams(-1, dp(52)));
        return button;
    }

    private void render(ConversationService service) {
        var mode = service.getSessionState();
        boolean idle = mode == ConversationService.SessionState.IDLE;
        status.setText(service.status());
        diagnostics.setText(String.join("\n", service.usage(), service.timing()).trim());
        account.setEnabled(idle && service.runtimeReady());
        account.setText(service.signedIn() ? "Sign out" : "Sign in with ChatGPT");
        check.setEnabled(idle);
        check.setText(service.runtimeReady() ? "Refresh account and usage" : "Retry App Server");
        if (!shownVoices.equals(service.voices())) {
            shownVoices = service.voices();
            var adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, shownVoices);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            voice.setAdapter(adapter);
            int selected = shownVoices.indexOf(service.voice());
            if (selected >= 0) voice.setSelection(selected);
        }
        voice.setEnabled(idle && !shownVoices.isEmpty());
        if (start != null) {
            start.setText(idle ? "Start conversation" : "Stop conversation");
            start.setEnabled(idle ? service.signedIn() && !shownVoices.isEmpty()
                    : mode != ConversationService.SessionState.STOPPING);
        }
        renderDiagnostic(service);
    }

    private void toggleConversation() {
        if (conversation.getSessionState() != ConversationService.SessionState.IDLE) {
            conversation.stopConversation();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}, 1);
        } else if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !getPreferences(MODE_PRIVATE).getBoolean("askedNotification", false)) {
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 1);
        } else {
            startVoiceService();
        }
    }

    private void startVoiceService() {
        if (conversation == null || voice.getSelectedItem() == null) return;
        conversation.selectVoice(voice.getSelectedItem().toString());
        try {
            startForegroundService(new Intent(this, ConversationService.class).setAction(ConversationService.START));
        } catch (IllegalStateException | SecurityException error) {
            status.setText("Android could not start microphone capture. Keep Moonshot open and try again.");
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != 1) return;
        getPreferences(MODE_PRIVATE).edit().putBoolean("askedNotification", true).apply();
        if (results.length == 0) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startVoiceService();
        else status.setText("Microphone permission is required for voice conversations.");
    }

    private void showDeviceLogin(org.json.JSONObject login) {
        if (isFinishing() || isDestroyed()) return;
        Uri url = Uri.parse(login.optString("verificationUrl"));
        if (!"https".equals(url.getScheme()) || !"auth.openai.com".equals(url.getHost())
                || url.getUserInfo() != null || !"/codex/device".equals(url.getPath())) {
            status.setText("App Server returned an unexpected sign-in destination.");
            return;
        }
        String code = login.optString("userCode");
        if (code.isBlank()) {
            status.setText("App Server did not return a sign-in code.");
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Sign in to ChatGPT")
                .setMessage("Enter this code in your browser to authorize Moonshot.\n\n" + code)
                .setNegativeButton("Close", null)
                .setPositiveButton("Open browser", (view, which) -> {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, url)); }
                    catch (ActivityNotFoundException error) { status.setText("No browser is available for sign-in."); }
                }).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }

    @Override public void onDestroy() {
        if (conversation != null) conversation.observe(null);
        unbindService(connection);
        super.onDestroy();
    }
}
