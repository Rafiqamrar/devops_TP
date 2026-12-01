/**
 * Étape 2 (pas encore implémentée) : index.
 * <p>
 * Points d'extension déjà présents : {@code AppendLog.append} renvoie l'offset de chaque ligne, et
 * {@code LogScanner} donne l'offset de chaque ligne lue. Un index primaire {@code _id → offset} évitera le
 * COLLSCAN de {@code findById}, et des index secondaires feront de même pour {@code find}. Les gains se mesureront
 * avec {@code QueryStats} (plan IXSCAN, bytesRead, docsExamined).
 */
package fr.enseirb.docdb.engine.index;
