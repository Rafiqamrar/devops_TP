/**
 * Étape 2 : les index, stockés sur disque.
 * <ul>
 *   <li>{@link fr.enseirb.docdb.engine.index.SortedIndexFile} : le fichier trié {@code <champ>.idx} (en-tête de 64 octets,
 *       entrées de 32 octets), lu par dichotomie avec {@code FileChannel.read(buffer, position)} ;</li>
 *   <li>{@link fr.enseirb.docdb.engine.index.IndexLog} : le journal {@code <champ>.idx.log}, par groupes terminés par une
 *       marque de couverture ;</li>
 *   <li>{@link fr.enseirb.docdb.engine.index.Index} : fichier trié + memtable + offsets morts, fusion au-delà d'un seuil ;</li>
 *   <li>{@link fr.enseirb.docdb.engine.index.IndexManager} : l'index primaire {@code _id} et les index secondaires d'une
 *       collection, {@code meta.json}, rattrapage et reconstruction depuis {@code data.jsonl}.</li>
 * </ul>
 * Le fichier d'index est la source de vérité ; le memtable n'est qu'un cache reconstruit en relisant le journal.
 */
package fr.enseirb.docdb.engine.index;
