package fr.enseirb.docdb.engine;

/**
 * Ce que les écritures ont coûté depuis l'ouverture de la collection : la mesure du « perte en écriture » des index.
 *
 * @param dataBytes  octets ajoutés à {@code data.jsonl}
 * @param indexBytes octets écrits pour les index : journaux {@code .idx.log} et fichiers triés réécrits par les fusions
 */
public record WriteStats(long dataBytes, long indexBytes) {

    /** Octets écrits au total pour un octet de données. */
    public double amplification() {
        return dataBytes == 0 ? 0 : (double) (dataBytes + indexBytes) / dataBytes;
    }
}
