package io.moonshot.nativeassistant;

import android.os.Bundle;
import android.service.voice.VoiceInteractionSession;
import android.service.voice.VoiceInteractionSessionService;

public final class AssistantSessionService extends VoiceInteractionSessionService {
    @Override public VoiceInteractionSession onNewSession(Bundle args) {
        Diagnostics.log("Session created" + Diagnostics.screen(this));
        return new VoiceInteractionSession(this) {
            private long wakeId;

            @Override public void onCreate() {
                super.onCreate();
                setUiEnabled(false);
            }

            @Override public void onPrepareShow(Bundle args, int flags) {
                setUiEnabled(false);
            }

            @Override public void onShow(Bundle args, int flags) {
                wakeId = args == null ? 0 : args.getLong(AssistantService.WAKE_ID);
                Diagnostics.log("Session shown in audio-only mode id=" + wakeId
                    + Diagnostics.screen(AssistantSessionService.this));
                AssistantService assistant = AssistantService.active;
                if (assistant == null || !assistant.sessionShown(wakeId, this)) finish();
            }

            @Override public void onHide() { closed("hidden"); }
            @Override public void onDestroy() { closed("destroyed"); super.onDestroy(); }

            private void closed(String event) {
                Diagnostics.log("Session " + event + " id=" + wakeId);
                AssistantService assistant = AssistantService.active;
                if (assistant != null) assistant.sessionClosed(wakeId, this);
                wakeId = 0;
            }
        };
    }
}
