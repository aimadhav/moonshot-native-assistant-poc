package io.homeassistant.companion.android.microwakeword;

import java.nio.ByteBuffer;

public final class MicroWakeWord implements AutoCloseable {
    static { System.loadLibrary("microwakeword"); }

    // The native engine reads model memory for its entire lifetime.
    private final ByteBuffer model;
    private final long handle;

    public MicroWakeWord(byte[] bytes, int stepMs, float cutoff, int window) {
        model = ByteBuffer.allocateDirect(bytes.length);
        model.put(bytes);
        model.rewind();
        handle = nativeCreate(model, 16000, stepMs, cutoff, window);
        if (handle == 0) throw new IllegalArgumentException("Native model initialization failed");
    }

    public boolean process(short[] samples) { return nativeProcessAudio(handle, samples); }
    public void reset() { nativeReset(handle); }
    @Override public void close() { nativeDestroy(handle); }

    private static native long nativeCreate(ByteBuffer model, int rate, int step, float cutoff, int window);
    private static native boolean nativeProcessAudio(long handle, short[] samples);
    private static native void nativeReset(long handle);
    private static native void nativeDestroy(long handle);
}
