package fr.enseirb.docdb.engine;

/**
 * État d'une collection.
 *
 * @param liveDocs      documents vivants (dernière ligne de l'{@code _id} = {@code put})
 * @param totalLines    lignes présentes dans le fichier
 * @param deadLines     lignes qu'une compaction supprimerait : anciennes versions, tombstones, lignes corrompues
 * @param corruptLines  lignes ignorées car le CRC ou le JSON est invalide (déjà comptées dans {@code deadLines})
 * @param fileSizeBytes taille du fichier {@code data.jsonl}
 */
public record CollectionStats(long liveDocs, long totalLines, long deadLines, long corruptLines, long fileSizeBytes) {
}
