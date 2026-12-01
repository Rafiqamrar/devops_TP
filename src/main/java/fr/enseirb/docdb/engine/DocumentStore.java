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

    /** Lecture par {@code _id}, par l'index primaire. */
    Result<Optional<ObjectNode>> findById(String id);

    /** Renvoie les documents vivants qui correspondent au filtre ; le planificateur choisit IXSCAN ou COLLSCAN. */
    Result<List<ObjectNode>> find(Filter filter, FindOptions options);

    /** {@code limit <= 0} = pas de limite. */
    default Result<List<ObjectNode>> find(Filter filter, int limit) {
        return find(filter, FindOptions.limit(limit));
    }

    /** Fusionne les champs de {@code patch} dans la version courante (sémantique {@code $set}). {@code false} si l'id est absent. */
    boolean update(String id, ObjectNode patch);

    /** Remplace le document entier. {@code false} si l'id est absent. */
    boolean replace(String id, ObjectNode doc);

    /** Ajoute un tombstone. {@code false} si l'id est absent. */
    boolean delete(String id);

    /**
     * Crée un index secondaire sur {@code field} (notation pointée acceptée), stocké dans {@code <field>.idx}.
     *
     * @return {@code false} si l'index existe déjà
     * @throws DuplicateKeyException si {@code unique} et que des documents partagent déjà une valeur
     */
    boolean createIndex(String field, boolean unique);

    /** @return {@code false} si l'index n'existe pas */
    boolean dropIndex(String field);

    /** L'index primaire {@code _id} puis les index secondaires. */
    List<IndexInfo> indexes();

    /** Reconstruit tous les index depuis {@code data.jsonl}. */
    void reindex();

    /** Fusionne les journaux d'index dans leurs fichiers triés. */
    void checkpoint();

    /** Octets écrits (données et index) depuis l'ouverture. */
    WriteStats writeStats();

    CompactionReport compact();

    CollectionStats stats();

    @Override
    void close();
}
