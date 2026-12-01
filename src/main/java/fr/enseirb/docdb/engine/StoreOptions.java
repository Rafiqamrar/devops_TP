package fr.enseirb.docdb.engine;

/**
 * Réglages d'une collection.
 *
 * @param fsync     politique de durabilité
 * @param batchSize taille des lots de {@code insertMany}, et nombre de lignes entre deux {@code force()} en mode BATCH
 */
public record StoreOptions(FsyncMode fsync, int batchSize) {

    public static final int DEFAULT_BATCH_SIZE = 1000;

    public StoreOptions {
        if (fsync == null) {
            throw new IllegalArgumentException("fsync obligatoire");
        }
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize doit être > 0");
        }
    }

    public static StoreOptions defaults() {
        return new StoreOptions(FsyncMode.ALWAYS, DEFAULT_BATCH_SIZE);
    }

    public static StoreOptions of(FsyncMode fsync) {
        return new StoreOptions(fsync, DEFAULT_BATCH_SIZE);
    }
}
