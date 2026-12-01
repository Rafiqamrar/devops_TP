package fr.enseirb.docdb.engine.partition;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.engine.Filter;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Comment une collection est découpée en partitions, selon la valeur d'un champ (la <em>clé de partition</em>).
 * <ul>
 *   <li>{@link #partitionFor} : à l'écriture, dans quelle partition ranger un document ;</li>
 *   <li>{@link #partitionsFor} : à la lecture, quelles partitions peuvent contenir un résultat (<em>partition
 *       pruning</em>). Une requête qui ne filtre pas sur la clé doit les lire toutes (<em>scatter-gather</em>).</li>
 * </ul>
 * Un document sans la clé (ou avec {@code null}) va dans la partition {@value #NULL_PARTITION}. La clé doit être une
 * valeur simple (nombre, chaîne, booléen) : un tableau ou un objet est refusé, comme une clé de sharding MongoDB.
 */
public sealed interface PartitionStrategy permits HashStrategy, RangeStrategy, ValueStrategy {

    String NULL_PARTITION = "p_null";

    /** Le champ qui sert de clé de partition (notation pointée acceptée). */
    String key();

    /** Les partitions connues d'avance, dans l'ordre d'affichage ({@value #NULL_PARTITION} comprise). */
    List<String> declared();

    /** La partition d'un document dont la clé vaut {@code keyValue} ({@code null} si la clé est absente). */
    String partitionFor(JsonNode keyValue);

    /**
     * Les partitions à lire pour ce filtre, parmi {@code all} (toutes les partitions existantes). Seules les conditions
     * sur la clé de partition servent ; sans elles, il faut tout lire.
     */
    Set<String> partitionsFor(Filter filter, Set<String> all);

    /** Description lisible, par exemple {@code hash(OwnerUserId) mod 8}. */
    String describe();

    ObjectNode toJson(ObjectMapper mapper);

    static PartitionStrategy fromJson(JsonNode node) {
        String key = node.path("key").asText();
        return switch (node.path("strategy").asText()) {
            case "hash" -> new HashStrategy(key, node.path("partitions").asInt());
            case "range" -> {
                List<JsonNode> bounds = new ArrayList<>();
                node.path("bounds").forEach(bounds::add);
                yield new RangeStrategy(key, bounds);
            }
            case "value" -> new ValueStrategy(key);
            default -> throw new IllegalArgumentException("stratégie de partitionnement inconnue : " + node.path("strategy"));
        };
    }

    // ------------------------------------------------------------------ utilitaires communs

    Pattern KEY_PATH = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_-]*(\\.[A-Za-z0-9_-]+)*");

    static String requireKey(String key) {
        if (key == null || !KEY_PATH.matcher(key).matches() || key.equals("_id")) {
            throw new IllegalArgumentException("clé de partition invalide : '" + key + "'"
                    + (("_id").equals(key) ? " (utilisez une clé métier : aucune requête ne filtre sur _id, sauf la lecture par id)" : ""));
        }
        return key;
    }

    static boolean isNull(JsonNode value) {
        return value == null || value.isNull() || value.isMissingNode();
    }

    /** Refuse un tableau ou un objet comme valeur de clé. */
    static JsonNode requireScalar(String key, JsonNode value) {
        if (value.isArray() || value.isObject()) {
            throw new IllegalArgumentException("la clé de partition " + key + " doit être une valeur simple, pas " + value);
        }
        return value;
    }

    /** Les conditions du filtre qui portent sur la clé. */
    static List<Filter.Condition> keyConditions(Filter filter, String key) {
        return filter.conditions().stream().filter(c -> c.path().equals(key)).toList();
    }

    /** Intersection de deux ensembles de partitions ; {@code null} veut dire « toutes ». */
    static Set<String> intersect(Set<String> a, Set<String> b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        Set<String> out = new LinkedHashSet<>(a);
        out.retainAll(b);
        return out;
    }

    /** Nom de dossier sûr pour une valeur. */
    static String sanitize(String text) {
        return text.replaceAll("[^A-Za-z0-9_-]", "_");
    }
}
