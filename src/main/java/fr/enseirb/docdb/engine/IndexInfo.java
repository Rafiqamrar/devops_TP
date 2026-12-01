package fr.enseirb.docdb.engine;

/**
 * État d'un index.
 *
 * @param field       champ indexé ({@code _id} pour l'index primaire)
 * @param unique      index unique
 * @param multikey    au moins un document a un tableau dans ce champ (une entrée par élément)
 * @param fileEntries entrées du fichier trié {@code <champ>.idx}
 * @param logEntries  entrées du journal {@code <champ>.idx.log} pas encore fusionnées
 * @param fileBytes   taille du fichier trié
 */
public record IndexInfo(String field, boolean unique, boolean multikey, long fileEntries, long logEntries, long fileBytes) {
}
