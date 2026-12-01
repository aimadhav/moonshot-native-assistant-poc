package io.moonshot.nativeassistant;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import java.util.function.Consumer;

final class ReplyAudio {
    private MediaPlayer player;

    boolean play(Context context, Runnable complete) {
        return play(context, success -> complete.run());
    }

    boolean play(Context context, Consumer<Boolean> complete) {
        try (var file = context.getResources().openRawResourceFd(R.raw.heard_you)) {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build());
            player.setDataSource(file.getFileDescriptor(), file.getStartOffset(), file.getLength());
            player.setOnCompletionListener(current -> {
                Diagnostics.log("Playback completed" + Diagnostics.screen(context));
                complete.accept(true);
            });
            player.setOnErrorListener((current, what, extra) -> {
                Diagnostics.log("Playback failed what=" + what + " extra=" + extra);
                complete.accept(false);
                return true;
            });
            player.setOnPreparedListener(current -> {
                if (current != player) return;
                try {
                    current.start();
                    Diagnostics.log("Playback started durationMs=" + current.getDuration()
                        + Diagnostics.screen(context));
                } catch (RuntimeException error) {
                    Diagnostics.log("Playback start failed " + error);
                    complete.accept(false);
                }
            });
            player.prepareAsync();
            return true;
        } catch (Exception error) {
            Diagnostics.log("Playback setup failed " + error);
            close();
            return false;
        }
    }

    void close() {
        if (player != null) {
            player.release();
            player = null;
        }
    }
}
