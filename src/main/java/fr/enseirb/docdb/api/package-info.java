/**
 * L'API REST (Spring Web) au-dessus du moteur : documents ({@link fr.enseirb.docdb.api.DocumentController}),
 * collections, index et partitions ({@link fr.enseirb.docdb.api.CollectionController}), état du nœud et du cluster
 * ({@link fr.enseirb.docdb.api.NodeController}). C'est le seul package (avec {@code DocDbApplication}) qui dépend de
 * Spring : le moteur, lui, n'en importe rien.
 */
package fr.enseirb.docdb.api;
