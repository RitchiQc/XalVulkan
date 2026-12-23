package org.xaltar.xalvulkan.nativevk;

/** Allocateur linéaire cyclique pour les données transitoires (UBO, staging par frame). */
public final class TransientArena {
    private final long capacity;
    private long cursor;

    public TransientArena(long capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacité invalide : " + capacity);
        }
        this.capacity = capacity;
    }

    public long capacity() {
        return capacity;
    }

    public long cursor() {
        return cursor;
    }

    public long remaining() {
        return capacity - cursor;
    }

    /** Réserve {@code size} octets alignés ; renvoie -1 si la fenêtre est pleine. */
    public long allocate(long size, long alignment) {
        if (size <= 0 || alignment <= 0) {
            throw new IllegalArgumentException("taille/alignement invalide : " + size + "/" + alignment);
        }
        long aligned = ((cursor + alignment - 1) / alignment) * alignment;
        if (aligned > capacity || size > capacity - aligned) {
            return -1;
        }
        cursor = aligned + size;
        return aligned;
    }

    public void reset() {
        cursor = 0;
    }
}
