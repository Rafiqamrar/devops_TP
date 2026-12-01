package fr.enseirb.docdb.engine.partition;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.engine.Filter;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Partitionnement par valeur : une partition par valeur de la clé ({@code PostTypeId = 1} → {@code v_1}).
 * <p>
 * Simple et lisible, mais très déséquilibré (questions et réponses n'ont pas le même nombre de documents) et inutilisable
 * avec beaucoup de valeurs différentes. Seule l'égalité (et {@code $in}) permet d'écarter des partitions. Les partitions
 * ne sont pas connues d'avance : ce sont les dossiers {@code v_*} existants.
 */
public record ValueStrategy(String key) implements PartitionStrategy {

    private static final Pattern SIMPLE = Pattern.compile("[A-Za-z0-9_-]{1,40}");

    public ValueStrategy {
        PartitionStrategy.requireKey(key);
    }

    @Override
    public List<String> declared() {
        return List.of(NULL_PARTITION);
    }

    @Override
    public String partitionFor(JsonNode keyValue) {
        if (PartitionStrategy.isNull(keyValue)) {
            return NULL_PARTITION;
        }
        PartitionStrategy.requireScalar(key, keyValue);
        String text = keyValue.isNumber() ? keyValue.decimalValue().stripTrailingZeros().toPlainString() : keyValue.asText();
        if (SIMPLE.matcher(text).matches()) {
            return "v_" + text;
        }
        // valeur avec des caractères interdits dans un nom de dossier : préfixe lisible + hachage pour rester unique
        String prefix = PartitionStrategy.sanitize(text.length() > 24 ? text.substring(0, 24) : text);
        int hash = Murmur3.hash32(text.getBytes(StandardCharsets.UTF_8), 0);
        return String.format(Locale.ROOT, "v_%s_%08x", prefix, hash);
    }

    @Override
    public Set<String> partitionsFor(Filter filter, Set<String> all) {
        Set<String> result = null;
        for (Filter.Condition c : PartitionStrategy.keyConditions(filter, key)) {
            Set<String> s = switch (c.op()) {
                case EQ -> point(c.operand());
                case IN -> {
                    Set<String> union = new LinkedHashSet<>();
                    c.operand().forEach(v -> union.addAll(point(v)));
                    yield union;
                }
                case GT, GTE, LT, LTE, NE -> null; // les noms de partitions ne gardent pas l'ordre des valeurs
            };
            result = PartitionStrategy.intersect(result, s);
        }
        return result == null ? all : result;
    }

    private Set<String> point(JsonNode v) {
        if (!PartitionStrategy.isNull(v) && (v.isArray() || v.isObject())) {
            return Set.of();
        }
        return Set.of(partitionFor(v));
    }

    @Override
    public String describe() {
        return "value(" + key + ") : une partition par valeur";
    }

    @Override
    public ObjectNode toJson(ObjectMapper mapper) {
        return mapper.createObjectNode().put("strategy", "value").put("key", key);
    }
}
