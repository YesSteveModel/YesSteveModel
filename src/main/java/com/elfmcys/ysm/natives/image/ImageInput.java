package com.elfmcys.ysm.natives.image;

/** An image source or an owned, already prepared display input. */
public interface ImageInput extends AutoCloseable {
    @Override
    void close();
}
