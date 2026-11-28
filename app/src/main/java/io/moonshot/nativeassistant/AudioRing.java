package io.moonshot.nativeassistant;

final class AudioRing {
    private final short[] buffer;
    private int next;
    private int size;

    AudioRing(int capacity) { buffer = new short[capacity]; }

    void append(short[] samples) {
        int length = Math.min(samples.length, buffer.length);
        int first = Math.min(length, buffer.length - next);
        System.arraycopy(samples, samples.length - length, buffer, next, first);
        System.arraycopy(samples, samples.length - length + first, buffer, 0, length - first);
        next = (next + length) % buffer.length;
        size = Math.min(buffer.length, size + length);
    }

    int size() { return size; }
    void clear() { next = 0; size = 0; }

    void copyTo(short[] output) {
        int start = (next + buffer.length - size) % buffer.length;
        int first = Math.min(size, buffer.length - start);
        System.arraycopy(buffer, start, output, 0, first);
        System.arraycopy(buffer, 0, output, first, size - first);
    }
}
