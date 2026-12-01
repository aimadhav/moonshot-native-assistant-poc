package io.moonshot.nativeassistant;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.BadParcelableException;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;
import java.util.function.Consumer;

/** Plays the acknowledgement for a one-shot wake sent by a paired detector. */
public final class DspWakeReceiver extends BroadcastReceiver {
    private static final String ACTION = "io.moonshot.intent.HARDWARE_WAKE";
    private static final long MAX_EVENT_AGE_MS = 5000;
    private static final long PLAYBACK_TIMEOUT_MS = 8000;
    private static long lastWakeAt = -1;
    private static boolean playing;

    @Override public void onReceive(Context context, Intent intent) {
        if (!ACTION.equals(intent.getAction())) return;
        ResultReceiver ack;
        try {
            ack = intent.getParcelableExtra("reply", ResultReceiver.class);
        } catch (BadParcelableException error) {
            Diagnostics.log("DSP wake ignored because the cross-process reply token was malformed");
            return;
        }
        long wakeAt = intent.getLongExtra("elapsedMs", -1);
        long now = SystemClock.elapsedRealtime();
        if (wakeAt < 0 || wakeAt > now || now - wakeAt > MAX_EVENT_AGE_MS || wakeAt <= lastWakeAt) {
            acknowledge(ack, false);
            return;
        }
        lastWakeAt = wakeAt;
        AssistantService assistant = AssistantService.active;
        if (playing || (assistant != null && assistant.armed())) {
            Diagnostics.log("DSP wake skipped because Moonshot audio is busy");
            acknowledge(ack, false);
            return;
        }

        Diagnostics.log("DSP_WAKE received deliveryMs=" + (now - wakeAt) + Diagnostics.screen(context));
        PendingResult pending = goAsync();
        ReplyAudio audio = new ReplyAudio();
        Handler handler = new Handler(Looper.getMainLooper());
        boolean[] completed = {false};
        playing = true;
        Consumer<Boolean> finish = success -> {
            if (completed[0]) return;
            completed[0] = true;
            handler.removeCallbacksAndMessages(null);
            audio.close();
            playing = false;
            acknowledge(ack, success);
            pending.finish();
        };
        handler.postDelayed(() -> {
            Diagnostics.log("DSP wake playback timeout");
            finish.accept(false);
        }, PLAYBACK_TIMEOUT_MS);
        if (!audio.play(context, finish)) finish.accept(false);
    }

    private static void acknowledge(ResultReceiver ack, boolean success) {
        if (ack != null) ack.send(success ? Activity.RESULT_OK : Activity.RESULT_CANCELED, null);
    }
}
