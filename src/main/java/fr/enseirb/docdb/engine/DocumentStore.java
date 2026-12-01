package fr.enseirb.docdb.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;

/**
 * Une collection de documents JSON (une "table").
 * <p>
 * Les documents renvoyés contiennent {@code _id} et leur version courante {@code _v}. À l'écriture, {@code _v}
 * est ignoré : c'est le moteur qui le calcule.
 */
public interface DocumentStore extends AutoCloseable {

    /** Insère un document. Génère un {@code _id} (UUID) s'il est absent et renvoie l'{@code _id}. */
    String insert(ObjectNode doc);

    /** Insère plusieurs documents avec un seul verrou et un {@code force()} par lot. Tout le lot est validé avant d'écrire. */
    List<String> insertMany(List<ObjectNode> docs);

    Result<Optional<ObjectNode>> findById(String id);

    /** Renvoie les documents vivants qui correspondent au filtre. {@code limit <= 0} = pas de limite. */
    Result<List<ObjectNode>> find(Filter filter, int limit);

    /** Fusionne les champs de {@code patch} dans la version courante (sémantique {@code $set}). {@code false} si l'id est absent. */
    boolean update(String id, ObjectNode patch);

    /** Remplace le document entier. {@code false} si l'id est absent. */
    boolean replace(String id, ObjectNode doc);

    /** Ajoute un tombstone. {@code false} si l'id est absent. */
    boolean delete(String id);

    CompactionReport compact();

    CollectionStats stats();

    @Override
    void close();
}
