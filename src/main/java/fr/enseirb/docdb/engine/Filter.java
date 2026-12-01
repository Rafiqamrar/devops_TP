package fr.enseirb.docdb.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Filtre façon MongoDB, évalué à la main sur un document JSON.
 * <ul>
 *   <li>égalité : {@code {"OwnerUserId": 41}} (41 et 41.0 sont égaux)</li>
 *   <li>opérateurs : {@code $eq $ne $gt $gte $lt $lte $in}, par exemple {@code {"Score": {"$gt": 100}}}</li>
 *   <li>ET implicite entre les champs : {@code {"PostTypeId": 1, "Score": {"$gte": 10, "$lt": 20}}}</li>
 *   <li>notation pointée : {@code {"owner.name": "bob"}} (un entier désigne un indice de tableau)</li>
 *   <li>champ tableau : la condition est vraie dès qu'un élément la vérifie, donc {@code {"Tags": "java"}} marche</li>
 *   <li>champ absent : seuls {@code $ne} et l'égalité à {@code null} le prennent</li>
 * </ul>
 * Les comparaisons d'ordre ne marchent qu'entre deux nombres, deux chaînes (ordre lexicographique, donc correct
 * pour les dates ISO-8601) ou deux booléens. Entre types différents, la condition est fausse.
 */
public final class Filter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Filter ALL = new Filter(List.of(), "{}");

    /** Les opérateurs supportés. */
    public enum Op { EQ, NE, GT, GTE, LT, LTE, IN }

    /** Une condition du filtre, telle que la voit le planificateur : {@code path op operand}. */
    public record Condition(String path, Op op, JsonNode operand) {
    }

    private record Term(String path, String[] segments, Op op, JsonNode operand) {
    }

    private final List<Term> conditions;
    private final String source;

    private Filter(List<Term> conditions, String source) {
        this.conditions = conditions;
        this.source = source;
    }

    /** Le filtre vide, qui accepte tout. */
    public static Filter all() {
        return ALL;
    }

    public static Filter parse(String json) {
        try {
            return of(MAPPER.readTree(json));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("filtre JSON invalide : " + e.getOriginalMessage(), e);
        }
    }

    public static Filter of(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return ALL;
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("un filtre doit être un objet JSON");
        }
        List<Term> conditions = new ArrayList<>();
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            String path = field.getKey();
            if (path.startsWith("$")) {
                throw new IllegalArgumentException("opérateur de premier niveau non supporté : " + path);
            }
            if (path.isEmpty() || path.startsWith(".") || path.endsWith(".") || path.contains("..")) {
                throw new IllegalArgumentException("chemin de champ invalide : '" + path + "'");
            }
            String[] segments = path.split("\\.");
            JsonNode value = field.getValue();
            if (isOperatorObject(value)) {
                for (Map.Entry<String, JsonNode> op : value.properties()) {
                    conditions.add(new Term(path, segments, parseOp(op.getKey(), op.getValue()), op.getValue()));
                }
            } else {
                conditions.add(new Term(path, segments, Op.EQ, value));
            }
        }
        return new Filter(List.copyOf(conditions), node.toString());
    }

    /** Filtre d'égalité sur un seul champ, par exemple {@code {"_id": "42"}}. */
    public static Filter eq(String path, JsonNode value) {
        return of(MAPPER.createObjectNode().set(path, value));
    }

    public boolean isEmpty() {
        return conditions.isEmpty();
    }

    /** Les conditions, dans l'ordre du filtre (ET implicite). */
    public List<Condition> conditions() {
        return conditions.stream().map(t -> new Condition(t.path(), t.op(), t.operand())).toList();
    }

    /** {@code true} si le document vérifie toutes les conditions (ET implicite). */
    public boolean matches(JsonNode doc) {
        for (Term c : conditions) {
            if (!test(c, resolve(doc, c.segments()))) {
                return false;
            }
        }
        return true;
    }

    /** La valeur d'un champ (notation pointée), avec les mêmes règles que les filtres ; {@code null} si absent. */
    public static JsonNode valueAt(JsonNode doc, String path) {
        return resolve(doc, path.split("\\."));
    }

    /** Égalité au sens des filtres : les nombres sont comparés par valeur (41 == 41.0). */
    public static boolean sameValue(JsonNode a, JsonNode b) {
        return deepEquals(a, b);
    }

    /** Ordre au sens des filtres ({@code $gt}, {@code $lt}…) ; {@code null} si les deux valeurs ne sont pas comparables. */
    public static Integer compareValues(JsonNode a, JsonNode b) {
        return compare(a, b);
    }

    @Override
    public String toString() {
        return source;
    }

    // ---------------------------------------------------------------- parsing

    /** {@code {"$gt": 1}} est un objet d'opérateurs ; {@code {"a": 1}} est une valeur littérale. Mélanger les deux est interdit. */
    private static boolean isOperatorObject(JsonNode value) {
        if (!value.isObject() || value.isEmpty()) {
            return false;
        }
        int operators = 0;
        for (Map.Entry<String, JsonNode> field : value.properties()) {
            if (field.getKey().startsWith("$")) {
                operators++;
            }
        }
        if (operators != 0 && operators != value.size()) {
            throw new IllegalArgumentException("mélange d'opérateurs et de champs dans " + value);
        }
        return operators > 0;
    }

    private static Op parseOp(String name, JsonNode operand) {
        Op op = switch (name) {
            case "$eq" -> Op.EQ;
            case "$ne" -> Op.NE;
            case "$gt" -> Op.GT;
            case "$gte" -> Op.GTE;
            case "$lt" -> Op.LT;
            case "$lte" -> Op.LTE;
            case "$in" -> Op.IN;
            default -> throw new IllegalArgumentException("opérateur non supporté : " + name);
        };
        if (op == Op.IN && !operand.isArray()) {
            throw new IllegalArgumentException("$in attend un tableau");
        }
        return op;
    }

    // ---------------------------------------------------------------- évaluation

    /** Suit le chemin pointé ; renvoie {@code null} si le champ est absent. */
    private static JsonNode resolve(JsonNode doc, String[] segments) {
        JsonNode current = doc;
        for (String segment : segments) {
            if (current == null) {
                return null;
            }
            if (current.isObject()) {
                current = current.get(segment);
            } else if (current.isArray() && isIndex(segment)) {
                current = current.get(Integer.parseInt(segment));
            } else {
                return null;
            }
        }
        return current;
    }

    private static boolean isIndex(String s) {
        if (s.isEmpty() || s.length() > 9) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean test(Term c, JsonNode value) {
        return switch (c.op()) {
            case EQ -> equalsMatch(value, c.operand());
            case NE -> !equalsMatch(value, c.operand());
            case IN -> {
                for (JsonNode candidate : c.operand()) {
                    if (equalsMatch(value, candidate)) {
                        yield true;
                    }
                }
                yield false;
            }
            case GT, GTE, LT, LTE -> compareMatch(value, c.operand(), c.op());
        };
    }

    private static boolean equalsMatch(JsonNode value, JsonNode operand) {
        if (operand.isNull()) {
            return value == null || value.isNull();
        }
        if (value == null) {
            return false;
        }
        if (value.isArray() && !operand.isArray()) {
            for (JsonNode element : value) {
                if (deepEquals(element, operand)) {
                    return true;
                }
            }
            return false;
        }
        return deepEquals(value, operand);
    }

    private static boolean compareMatch(JsonNode value, JsonNode operand, Op op) {
        if (value == null) {
            return false;
        }
        if (value.isArray()) {
            for (JsonNode element : value) {
                if (compareMatch(element, operand, op)) {
                    return true;
                }
            }
            return false;
        }
        Integer cmp = compare(value, operand);
        if (cmp == null) {
            return false;
        }
        return switch (op) {
            case GT -> cmp > 0;
            case GTE -> cmp >= 0;
            case LT -> cmp < 0;
            case LTE -> cmp <= 0;
            default -> throw new IllegalStateException(op.name());
        };
    }

    /** Compare deux valeurs de même nature ; {@code null} si elles ne sont pas comparables. */
    static Integer compare(JsonNode a, JsonNode b) {
        if (a.isNumber() && b.isNumber()) {
            return compareNumbers(a, b);
        }
        if (a.isTextual() && b.isTextual()) {
            return Integer.signum(a.textValue().compareTo(b.textValue()));
        }
        if (a.isBoolean() && b.isBoolean()) {
            return Boolean.compare(a.booleanValue(), b.booleanValue());
        }
        return null;
    }

    /** Entiers : comparaison exacte en {@code long}. Sinon {@code BigDecimal}, qui ignore l'échelle (41 == 41.0). */
    private static int compareNumbers(JsonNode a, JsonNode b) {
        if (a.isIntegralNumber() && b.isIntegralNumber() && a.canConvertToLong() && b.canConvertToLong()) {
            return Long.compare(a.longValue(), b.longValue());
        }
        return a.decimalValue().compareTo(b.decimalValue());
    }

    /** Égalité structurelle, où les nombres sont comparés par valeur et non par type Java. */
    private static boolean deepEquals(JsonNode a, JsonNode b) {
        if (a.isNumber() && b.isNumber()) {
            return compareNumbers(a, b) == 0;
        }
        if (a.isObject() && b.isObject()) {
            if (a.size() != b.size()) {
                return false;
            }
            for (Map.Entry<String, JsonNode> field : a.properties()) {
                JsonNode other = b.get(field.getKey());
                if (other == null || !deepEquals(field.getValue(), other)) {
                    return false;
                }
            }
            return true;
        }
        if (a.isArray() && b.isArray()) {
            if (a.size() != b.size()) {
                return false;
            }
            for (int i = 0; i < a.size(); i++) {
                if (!deepEquals(a.get(i), b.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return a.equals(b);
    }
}
