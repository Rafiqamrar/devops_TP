package fr.enseirb.docdb.engine.index;

import java.util.HashSet;
import java.util.Set;

/** Compteurs d'une requête : ce qu'elle a lu dans les index et dans les données. Pas thread-safe (une par requête). */
public final class IoStats {

    private long indexBytes;
    private long dataBytes;
    private long keysExamined;
    private long docsExamined;
    private final Set<String> files = new HashSet<>();

    public void indexRead(String file, long bytes) {
        indexBytes += bytes;
        files.add(file);
    }

    public void dataRead(String file, long bytes) {
        dataBytes += bytes;
        docsExamined++;
        files.add(file);
    }

    public void keysExamined(long count) {
        keysExamined += count;
    }

    public long indexBytes() {
        return indexBytes;
    }

    public long dataBytes() {
        return dataBytes;
    }

    public long bytes() {
        return indexBytes + dataBytes;
    }

    public long keysExamined() {
        return keysExamined;
    }

    public long docsExamined() {
        return docsExamined;
    }

    public int filesTouched() {
        return files.size();
    }
}
