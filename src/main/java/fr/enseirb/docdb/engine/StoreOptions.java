package fr.enseirb.docdb.engine;

/**
 * Réglages d'une collection.
 *
 * @param fsync             politique de durabilité
 * @param batchSize         taille des lots de {@code insertMany}, et nombre de lignes entre deux {@code force()} en mode BATCH
 * @param indexLogThreshold nombre d'entrées du journal d'un index au-delà duquel il est fusionné dans le fichier trié
 */
public record StoreOptions(FsyncMode fsync, int batchSize, int indexLogThreshold) {

    public static final int DEFAULT_BATCH_SIZE = 1000;
    public static final int DEFAULT_INDEX_LOG_THRESHOLD = 10_000;

    public StoreOptions {
        if (fsync == null) {
            throw new IllegalArgumentException("fsync obligatoire");
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize doit être > 0");
        }
        if (indexLogThreshold <= 0) {
            throw new IllegalArgumentException("indexLogThreshold doit être > 0");
        }
    }

    public static StoreOptions defaults() {
        return of(FsyncMode.ALWAYS);
    }

    public static StoreOptions of(FsyncMode fsync) {
        return new StoreOptions(fsync, DEFAULT_BATCH_SIZE, DEFAULT_INDEX_LOG_THRESHOLD);
    }

    public StoreOptions withIndexLogThreshold(int threshold) {
        return new StoreOptions(fsync, batchSize, threshold);
    }
}
