package fr.enseirb.docdb.engine.partition;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.engine.Filter;
import fr.enseirb.docdb.engine.index.IndexKey;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Partitionnement par hachage : {@code partition = murmur3(clé) mod N}.
 * <p>
 * Répartition équilibrée des <em>clés</em> (idéal pour le sharding de l'étape 5), mais une plage sur la clé doit lire
 * toutes les partitions : seules l'égalité et {@code $in} permettent d'en écarter. La valeur est hachée sous sa forme
 * canonique, donc {@code 41} et {@code 41.0} tombent dans la même partition, comme les filtres les considèrent égaux.
 */
public record HashStrategy(String key, int partitions) implements PartitionStrategy {

    public HashStrategy {
        PartitionStrategy.requireKey(key);
        if (partitions < 1 || partitions > 1000) {
            throw new IllegalArgumentException("nombre de partitions entre 1 et 1000 : " + partitions);
        }
    }

    @Override
    public List<String> declared() {
        List<String> names = new ArrayList<>(partitions + 1);
        for (int i = 0; i < partitions; i++) {
            names.add(name(i));
        }
        names.add(NULL_PARTITION);
        return names;
    }

    @Override
    public String partitionFor(JsonNode keyValue) {
        if (PartitionStrategy.isNull(keyValue)) {
            return NULL_PARTITION;
        }
        PartitionStrategy.requireScalar(key, keyValue);
        int hash = Murmur3.hash32(IndexKey.canonical(keyValue).getBytes(StandardCharsets.UTF_8), 0);
        return name(Math.floorMod(hash, partitions));
    }

    @Override
    public Set<String> partitionsFor(Filter filter, Set<String> all) {
        Set<String> result = null;
        for (Filter.Condition c : PartitionStrategy.keyConditions(filter, key)) {
            Set<String> s = switch (c.op()) {
                case EQ -> scalarOrEmpty(c.operand());
                case IN -> {
                    Set<String> union = new LinkedHashSet<>();
                    c.operand().forEach(v -> union.addAll(scalarOrEmpty(v)));
                    yield union;
                }
                case GT, GTE, LT, LTE -> {
                    // le hachage ne garde pas l'ordre : une plage peut tomber partout, sauf dans p_null
                    Set<String> notNull = new LinkedHashSet<>(all);
                    notNull.remove(NULL_PARTITION);
                    yield notNull;
                }
                case NE -> null;
            };
            result = PartitionStrategy.intersect(result, s);
        }
        return result == null ? all : result;
    }

    private Set<String> scalarOrEmpty(JsonNode value) {
        if (!PartitionStrategy.isNull(value) && (value.isArray() || value.isObject())) {
            return Set.of(); // aucune clé n'est un tableau ou un objet
        }
        return Set.of(partitionFor(value));
    }

    private String name(int i) {
        int width = Math.max(2, Integer.toString(partitions - 1).length());
        return String.format(Locale.ROOT, "p%0" + width + "d", i);
    }

    @Override
    public String describe() {
        return "hash(" + key + ") mod " + partitions;
    }

    @Override
    public ObjectNode toJson(ObjectMapper mapper) {
        return mapper.createObjectNode().put("strategy", "hash").put("key", key).put("partitions", partitions);
    }
}
