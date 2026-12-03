package ru.knigotor.core;

import java.io.IOException;
import java.io.OutputStream;

/** RAR is intentionally unavailable in this edition. */
public final class SparseRar {
    private SparseRar() {
    }

    public static boolean isSupported() {
        return false;
    }

    public static final class EntryNotFoundException extends IOException {
        EntryNotFoundException() {
            super("Книга не найдена в архиве RAR.");
        }
    }

    public static void extract(SparseZip.Range source, long archiveSize, String entryName, OutputStream output)
            throws IOException {
        throw new IOException("Эта сборка не распаковывает RAR. Нужна сборка с поддержкой RAR.");
    }
}
