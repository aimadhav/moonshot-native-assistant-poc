package io.moonshot.nativeassistant;

import java.util.Arrays;

public final class AudioRingTest {
    public static void main(String[] args) {
        AudioRing ring = new AudioRing(4);
        ring.append(new short[]{1, 2, 3});
        ring.append(new short[]{4, 5, 6});
        short[] capture = new short[6];
        ring.copyTo(capture);
        if (!Arrays.equals(capture, new short[]{3, 4, 5, 6, 0, 0})) {
            throw new AssertionError("Pre-roll samples must be in chronological order before post-wake audio");
        }
        ring.clear();
        ring.append(new short[]{8});
        if (ring.size() != 1) throw new AssertionError("A new wake must start with an empty pre-roll");
        short[] next = new short[1];
        ring.copyTo(next);
        if (next[0] != 8) throw new AssertionError("Old audio leaked into the next wake");
    }
}
