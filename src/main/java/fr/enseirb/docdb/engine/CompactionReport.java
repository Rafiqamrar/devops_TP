package fr.enseirb.docdb.engine;

/** Bilan d'une compaction : taille du journal avant et après. */
public record CompactionReport(long linesBefore, long linesAfter, long bytesBefore, long bytesAfter, long micros) {

    public long linesRemoved() {
        return linesBefore - linesAfter;
    }

    public long bytesReclaimed() {
        return bytesBefore - bytesAfter;
    }
}
