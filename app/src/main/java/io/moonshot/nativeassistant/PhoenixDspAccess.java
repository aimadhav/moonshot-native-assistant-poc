package io.moonshot.nativeassistant;

import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.os.Build;
import android.service.voice.VoiceInteractionService;
import java.util.Locale;

final class PhoenixDspAccess {
    private static final String DETECTOR = "android.service.voice.AlwaysOnHotwordDetector";

    private PhoenixDspAccess() {}

    static void report(VoiceInteractionService service) {
        if (!VoiceInteractionService.isActiveService(service,
            new ComponentName(service, AssistantService.class))) return;

        Diagnostics.log("Phoenix DSP access package=" + service.getPackageName()
            + " sdk=" + Build.VERSION.SDK_INT + " device=" + Build.DEVICE
            + " build=" + Build.VERSION.INCREMENTAL
            + " recordAudio=" + granted(service, "RECORD_AUDIO")
            + " captureHotword=" + granted(service, "CAPTURE_AUDIO_HOTWORD")
            + " manageKeyphrases=" + granted(service, "MANAGE_VOICE_KEYPHRASES")
            + " enrollmentApp=" + granted(service, "KEYPHRASE_ENROLLMENT_APPLICATION"));

        // Look up the members used by the pinned Qualcomm contract under this service's own UID.
        // A missing member can also mean Android filtered it as a non-SDK interface.
        inspect("detectorFactory", () -> VoiceInteractionService.class.getMethod(
            "createAlwaysOnHotwordDetector", String.class, Locale.class, Class.forName(DETECTOR + "$Callback")));
        inspect("detectorSoundTriggerSession", () -> Class.forName(DETECTOR).getDeclaredField("mSoundTriggerSession"));
        inspect("detectorCallbackBinder", () -> Class.forName(DETECTOR).getDeclaredField("mInternalCallback"));
        inspect("keyphraseModelManager", () -> VoiceInteractionService.class.getMethod("createKeyphraseModelManager"));
    }

    private static boolean granted(VoiceInteractionService service, String permission) {
        return service.checkSelfPermission("android.permission." + permission) == PackageManager.PERMISSION_GRANTED;
    }

    private static void inspect(String label, MemberLookup lookup) {
        try {
            lookup.find();
            Diagnostics.log("Phoenix DSP access " + label + "=visible");
        } catch (ReflectiveOperationException | LinkageError | SecurityException error) {
            Diagnostics.log("Phoenix DSP access " + label + "=unavailable ("
                + error.getClass().getSimpleName() + ")");
        }
    }

    private interface MemberLookup {
        Object find() throws ReflectiveOperationException;
    }
}
