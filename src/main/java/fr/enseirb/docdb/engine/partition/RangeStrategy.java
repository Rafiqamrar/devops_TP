package fr.enseirb.docdb.engine.partition;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.engine.Filter;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Partitionnement par plage : des bornes triées {@code b1 < b2 < … < bk} découpent les valeurs en {@code k + 1}
 * intervalles {@code ]−∞, b1[, [b1, b2[, …, [bk, +∞[}. La partition {@code [bi, bi+1[} s'appelle {@code p_<bi>}, la
 * première {@code p_min}.
 * <p>
 * Avec {@code CreationDate} et des bornes {@code "2011", "2012", …}, chaque partition contient une année : les dates
 * ISO-8601 se comparent comme des chaînes ({@code "2012-03-05T…" >= "2012"}). Une requête sur une plage de dates ne lit
 * que les partitions de la plage. Inconvénient : la partition de l'année en cours reçoit toutes les écritures
 * (partition chaude).
 */
public record RangeStrategy(String key, List<JsonNode> bounds) implements PartitionStrategy {

    public RangeStrategy {
        PartitionStrategy.requireKey(key);
        if (bounds == null || bounds.isEmpty()) {
            throw new IllegalArgumentException("une stratégie par plage a besoin d'au moins une borne");
        }
        bounds = List.copyOf(bounds);
        for (JsonNode b : bounds) {
            if (!(b.isNumber() || b.isTextual())) {
                throw new IllegalArgumentException("borne invalide (nombre ou chaîne attendu) : " + b);
            }
        }
        for (int i = 1; i < bounds.size(); i++) {
            Integer cmp = Filter.compareValues(bounds.get(i - 1), bounds.get(i));
            if (cmp == null || cmp >= 0) {
                throw new IllegalArgumentException("les bornes doivent être de même type et strictement croissantes : "
                        + bounds.get(i - 1) + " puis " + bounds.get(i));
            }
        }
    }

    @Override
    public List<String> declared() {
        List<String> names = new ArrayList<>(bounds.size() + 2);
        Set<String> seen = new HashSet<>();
        names.add("p_min");
        seen.add("p_min");
        for (int i = 0; i < bounds.size(); i++) {
            String name = "p_" + PartitionStrategy.sanitize(bounds.get(i).asText());
            if (!seen.add(name)) {
                name = name + "_" + i;
                seen.add(name);
            }
            names.add(name);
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
        if (Filter.compareValues(keyValue, bounds.get(0)) == null) {
            throw new IllegalArgumentException("la valeur " + keyValue + " de la clé " + key
                    + " n'est pas comparable aux bornes " + bounds);
        }
        return declared().get(index(keyValue));
    }

    @Override
    public Set<String> partitionsFor(Filter filter, Set<String> all) {
        List<String> names = declared();
        Set<String> result = null;
        for (Filter.Condition c : PartitionStrategy.keyConditions(filter, key)) {
            JsonNode v = c.operand();
            Set<String> s = switch (c.op()) {
                case EQ -> point(v);
                case IN -> {
                    Set<String> union = new LinkedHashSet<>();
                    v.forEach(x -> union.addAll(point(x)));
                    yield union;
                }
                case GT, GTE -> comparable(v) ? slice(names, index(v), bounds.size()) : Set.of();
                case LT -> {
                    if (!comparable(v)) {
                        yield Set.of();
                    }
                    int hi = index(v);
                    // v est la borne basse de la partition hi : « < v » n'y trouve rien
                    if (hi > 0 && Filter.compareValues(bounds.get(hi - 1), v) == 0) {
                        hi--;
                    }
                    yield slice(names, 0, hi);
                }
                case LTE -> comparable(v) ? slice(names, 0, index(v)) : Set.of();
                case NE -> null;
            };
            result = PartitionStrategy.intersect(result, s);
        }
        if (result == null) {
            return all;
        }
        Set<String> existing = new LinkedHashSet<>(result);
        existing.retainAll(all);
        return existing;
    }

    /** Numéro de la partition qui contient {@code v} : le nombre de bornes {@code <= v}. */
    private int index(JsonNode v) {
        int i = 0;
        while (i < bounds.size() && Filter.compareValues(bounds.get(i), v) <= 0) {
            i++;
        }
        return i;
    }

    private boolean comparable(JsonNode v) {
        return !PartitionStrategy.isNull(v) && !v.isArray() && !v.isObject() && Filter.compareValues(v, bounds.get(0)) != null;
    }

    private Set<String> point(JsonNode v) {
        if (PartitionStrategy.isNull(v)) {
            return Set.of(NULL_PARTITION);
        }
        return comparable(v) ? Set.of(declared().get(index(v))) : Set.of();
    }

    private static Set<String> slice(List<String> names, int from, int to) {
        return new LinkedHashSet<>(names.subList(from, to + 1));
    }

    @Override
    public String describe() {
        return "range(" + key + ") en " + (bounds.size() + 1) + " plages, bornes " + bounds;
    }

    @Override
    public ObjectNode toJson(ObjectMapper mapper) {
        ObjectNode node = mapper.createObjectNode().put("strategy", "range").put("key", key);
        ArrayNode array = node.putArray("bounds");
        bounds.forEach(array::add);
        return node;
    }
}
