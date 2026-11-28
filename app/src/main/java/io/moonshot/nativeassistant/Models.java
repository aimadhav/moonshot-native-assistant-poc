package io.moonshot.nativeassistant;

import android.content.Context;
import io.homeassistant.companion.android.microwakeword.MicroWakeWord;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

enum Models {
    JARVIS("Hey Jarvis", 0.97f),
    PHOENIX("Hey Phoenix", 0.95f);

    private static final String PHOENIX_SHA256 =
        "3c6faf202f06324f06a8f9e44432040a2e205915a509eed2181760142fef1261";
    final String label;
    final float defaultThreshold;

    Models(String label, float defaultThreshold) {
        this.label = label;
        this.defaultThreshold = defaultThreshold;
    }

    static java.io.File phoenixFile(Context context) {
        return new java.io.File(context.getFilesDir(), "hey_phoenix.tflite");
    }

    byte[] bytes(Context context) throws IOException {
        if (this == PHOENIX) return Files.readAllBytes(phoenixFile(context).toPath());
        try (var input = context.getAssets().open("hey_jarvis.tflite")) {
            return input.readAllBytes();
        }
    }

    static void checkPhoenix(byte[] bytes) throws IOException {
        try {
            var hash = new StringBuilder();
            for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) {
                hash.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            }
            if (!hash.toString().equals(PHOENIX_SHA256)) {
                throw new IOException("File differs from the reviewed Phoenix model");
            }
        } catch (NoSuchAlgorithmException error) {
            throw new AssertionError(error);
        }
    }

    MicroWakeWord open(Context context, float threshold) throws IOException {
        byte[] data = bytes(context);
        if (this == PHOENIX) checkPhoenix(data);
        return new MicroWakeWord(data, 10, threshold, 5);
    }

    @Override public String toString() { return label; }
}
