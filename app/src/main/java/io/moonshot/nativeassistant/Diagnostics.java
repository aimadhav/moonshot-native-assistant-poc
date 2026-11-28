package io.moonshot.nativeassistant;

import android.app.KeyguardManager;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import java.util.ArrayDeque;

final class Diagnostics {
    private static final ArrayDeque<String> entries = new ArrayDeque<>();

    static synchronized void log(String message) {
        String entry = SystemClock.elapsedRealtime() + "ms " + message;
        Log.i("MoonshotAssist", entry);
        if (entries.size() == 160) entries.removeFirst();
        entries.addLast(entry);
    }

    static synchronized String report() { return String.join("\n", entries); }

    static String screen(Context context) {
        PowerManager power = context.getSystemService(PowerManager.class);
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        Display display = context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        return " interactive=" + power.isInteractive() + " locked=" + keyguard.isKeyguardLocked()
            + " display=" + (display == null ? "unknown" : switch (display.getState()) {
                case Display.STATE_OFF -> "OFF";
                case Display.STATE_ON -> "ON";
                case Display.STATE_DOZE -> "DOZE";
                case Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND";
                default -> Integer.toString(display.getState());
            });
    }
}
