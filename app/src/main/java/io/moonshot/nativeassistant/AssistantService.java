package io.moonshot.nativeassistant;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.service.voice.VoiceInteractionService;
import android.service.voice.VoiceInteractionSession;

public final class AssistantService extends VoiceInteractionService {
    static final String WAKE_ID = "io.moonshot.nativeassistant.WAKE_ID";
    private static final String STOP = "io.moonshot.nativeassistant.STOP";
    private static final String CHANNEL = "listener";
    static AssistantService active;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ReplyAudio reply = new ReplyAudio();
    private WakeCapture capture;
    private PowerManager.WakeLock lock;
    private VoiceInteractionSession session;
    private long wakeId;
    private long requestedAt;
    private short[] pendingClip;
    private short[] lastClip;
    private boolean replying;
    private boolean shuttingDown;

    @Override public void onReady() {
        super.onReady();
        if (shuttingDown) return;
        active = this;
        setDisabledShowContext(VoiceInteractionSession.SHOW_WITH_ASSIST
            | VoiceInteractionSession.SHOW_WITH_SCREENSHOT);
        Diagnostics.log("Default assistant ready" + Diagnostics.screen(this));
        PhoenixDspAccess.report(this);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            disarm();
            stopSelfResult(startId);
        }
        return START_NOT_STICKY;
    }

    @Override public void onLaunchVoiceAssistFromKeyguard() {
        Diagnostics.log("Android requested assist from keyguard" + Diagnostics.screen(this));
    }

    boolean armed() { return capture != null; }
    short[] lastClip() { return lastClip; }

    boolean arm(Models model, float threshold) {
        if (capture != null) return false;
        if (!isActiveService(this, new ComponentName(this, AssistantService.class))
            || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Diagnostics.log("Arm requires default assistant role and microphone permission");
            return false;
        }
        try {
            var notifications = getSystemService(NotificationManager.class);
            notifications.createNotificationChannel(new NotificationChannel(CHANNEL,
                "Wake-word listening", NotificationManager.IMPORTANCE_LOW));
            int pendingFlags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
            var open = PendingIntent.getActivity(this, 0, new Intent(this, SetupActivity.class), pendingFlags);
            var stop = PendingIntent.getService(this, 1, new Intent(this, AssistantService.class)
                .setAction(STOP), pendingFlags);
            var notice = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Moonshot is listening")
                .setContentText(model.label)
                .setContentIntent(open)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .build();
            startForeground(1, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            lock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Moonshot:WakeCapture");
            lock.acquire();
            var listener = new CaptureEvents();
            capture = new WakeCapture(this, model, threshold, listener);
            listener.owner = capture;
            new Thread(capture, "Moonshot capture").start();
            Diagnostics.log("Armed foreground microphone and partial CPU wake lock" + Diagnostics.screen(this));
            return true;
        } catch (RuntimeException error) {
            Diagnostics.log("Arm failed " + error);
            disarm();
            return false;
        }
    }

    private final class CaptureEvents implements WakeCapture.Listener {
        private WakeCapture owner;

        @Override public void triggered(long id) {
            main.post(() -> { if (capture == owner) requestSession(id); });
        }

        @Override public void captured(long id, short[] clip) {
            main.post(() -> {
                if (capture != owner || wakeId != id) return;
                pendingClip = clip;
                lastClip = clip;
                maybeReply();
            });
        }

        @Override public void stopped(WakeCapture source, String failure) {
            main.post(() -> {
                if (capture != source) return;
                Diagnostics.log("Capture worker stopped reason=" + failure);
                disarm();
            });
        }
    }

    private void requestSession(long id) {
        wakeId = id;
        requestedAt = SystemClock.elapsedRealtime();
        var args = new Bundle();
        args.putLong(WAKE_ID, id);
        WakeCapture owner = capture;
        Diagnostics.log("Requesting windowless session id=" + id + Diagnostics.screen(this));
        try {
            showSession(args, 0);
            main.postDelayed(() -> {
                if (capture == owner && wakeId == id && session == null) {
                    Diagnostics.log("Session activation timeout id=" + id + Diagnostics.screen(this));
                    endWake(true);
                }
            }, 2500);
        } catch (RuntimeException error) {
            Diagnostics.log("Session request failed " + error);
            endWake(true);
        }
    }

    boolean sessionShown(long id, VoiceInteractionSession shown) {
        if (id == 0) return false;
        if (wakeId != id || capture == null) return false;
        session = shown;
        Diagnostics.log("Session activation took " + (SystemClock.elapsedRealtime() - requestedAt) + "ms");
        maybeReply();
        return true;
    }

    void sessionClosed(long id, VoiceInteractionSession closed) {
        if (wakeId == id && session == closed) endWake(false);
    }

    private void maybeReply() {
        if (session == null || pendingClip == null || replying) return;
        replying = true;
        long id = wakeId;
        WakeCapture owner = capture;
        Runnable done = () -> { if (capture == owner && wakeId == id) endWake(true); };
        Diagnostics.log("Reply requested id=" + id + " capturedMs=" + pendingClip.length / 16);
        if (reply.play(this, done)) main.postDelayed(done, 8000);
        else done.run();
    }

    private void endWake(boolean finishSession) {
        long completed = wakeId;
        wakeId = 0;
        pendingClip = null;
        replying = false;
        reply.close();
        VoiceInteractionSession ended = session;
        session = null;
        if (finishSession && ended != null) {
            try { ended.finish(); }
            catch (RuntimeException error) { Diagnostics.log("Session finish failed " + error); }
        }
        if (capture != null && completed != 0) capture.rearm(completed);
    }

    void disarm() {
        WakeCapture worker = capture;
        capture = null;
        endWake(true);
        lastClip = null;
        if (worker != null) worker.stop();
        if (lock != null) {
            if (lock.isHeld()) lock.release();
            lock = null;
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        Diagnostics.log("Disarmed" + Diagnostics.screen(this));
    }

    @Override public void onShutdown() {
        shuttingDown = true;
        Diagnostics.log("Assistant shutdown");
        disarm();
        if (active == this) active = null;
        super.onShutdown();
    }

    @Override public void onDestroy() {
        shuttingDown = true;
        Diagnostics.log("Assistant destroyed");
        disarm();
        if (active == this) active = null;
        super.onDestroy();
    }
}
