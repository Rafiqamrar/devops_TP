package fr.enseirb.docdb.engine.partition;

/**
 * État d'une partition.
 *
 * @param partition     nom de la partition (son dossier)
 * @param liveDocs      documents vivants
 * @param fileSizeBytes taille de son {@code data.jsonl}
 */
public record PartitionInfo(String partition, long liveDocs, long fileSizeBytes) {
}
