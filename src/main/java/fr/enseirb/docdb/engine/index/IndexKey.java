package fr.enseirb.docdb.engine.index;

import com.fasterxml.jackson.databind.JsonNode;
import fr.enseirb.docdb.engine.Filter;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Clé normalisée d'un index : 16 octets dont l'<b>ordre des octets</b> (comparaison non signée) est l'ordre des
 * valeurs. C'est ce qui permet la recherche dichotomique directement sur le fichier.
 * <pre>
 * octet 0      : type   0x05 null/absent · 0x10 nombre · 0x20 chaîne · 0x40 booléen
 * octets 1..15 : valeur
 *   nombre  : le double IEEE 754 en big-endian, bit de signe inversé pour un positif, tous les bits
 *             inversés pour un négatif (ainsi -3 &lt; -1 &lt; 0 &lt; 2.5 &lt; 41 octet par octet)
 *   chaîne  : les 15 premiers octets UTF-8, complétés par des zéros (préfixe tronqué)
 *   booléen : 0 ou 1
 * </pre>
 * Une clé est <em>exacte</em> si deux valeurs de même clé sont forcément égales. Ce n'est pas le cas d'une chaîne
 * de plus de 15 octets (préfixe), ni d'un entier au-delà de 2⁵³ (arrondi en double) : le document pointé est alors
 * toujours relu et revérifié, ce qui coûte une lecture mais ne donne jamais de faux résultat.
 */
public final class IndexKey {

    public static final int SIZE = 16;
    public static final byte T_NULL = 0x05;
    public static final byte T_NUMBER = 0x10;
    public static final byte T_STRING = 0x20;
    public static final byte T_BOOL = 0x40;

    private static final int VALUE_BYTES = SIZE - 1;
    private static final long MAX_EXACT_LONG = 1L << 53;

    /**
     * @param bytes la clé de 16 octets
     * @param exact deux valeurs de même clé sont égales
     * @param value la valeur d'origine (pour revérifier un index unique)
     */
    public record Key(byte[] bytes, boolean exact, JsonNode value) {
    }

    private IndexKey() {
    }

    /** Clé d'une valeur scalaire. Absent ou {@code null} donne la clé NULL. Objet ou tableau : {@code null} (non indexable). */
    public static Key of(JsonNode value) {
        byte[] k = new byte[SIZE];
        if (value == null || value.isNull() || value.isMissingNode()) {
            k[0] = T_NULL;
            return new Key(k, true, value);
        }
        if (value.isNumber()) {
            double d = value.doubleValue();
            if (d == 0.0) {
                d = 0.0; // -0.0 et 0.0 sont égaux pour les filtres : même clé
            }
            long bits = Double.doubleToLongBits(d);
            bits = bits < 0 ? ~bits : bits ^ Long.MIN_VALUE;
            k[0] = T_NUMBER;
            for (int i = 0; i < 8; i++) {
                k[1 + i] = (byte) (bits >>> (56 - 8 * i));
            }
            return new Key(k, exactNumber(value, d), value);
        }
        if (value.isTextual()) {
            byte[] utf8 = value.textValue().getBytes(StandardCharsets.UTF_8);
            k[0] = T_STRING;
            System.arraycopy(utf8, 0, k, 1, Math.min(utf8.length, VALUE_BYTES));
            return new Key(k, utf8.length <= VALUE_BYTES && !containsZero(utf8), value);
        }
        if (value.isBoolean()) {
            k[0] = T_BOOL;
            k[1] = (byte) (value.booleanValue() ? 1 : 0);
            return new Key(k, true, value);
        }
        return null;
    }

    /**
     * Les clés d'un document pour le champ {@code path} (notation pointée). Un tableau donne une clé par élément
     * scalaire distinct (index <em>multikey</em>, comme MongoDB) ; un tableau vide ou un objet ne donne aucune clé.
     */
    public static List<Key> keysOf(JsonNode doc, String path) {
        JsonNode value = Filter.valueAt(doc, path);
        if (value != null && value.isArray()) {
            List<Key> keys = new ArrayList<>();
            Set<ByteBuffer> seen = new HashSet<>();
            for (JsonNode element : value) {
                Key key = of(element);
                if (key != null && seen.add(ByteBuffer.wrap(key.bytes()))) {
                    keys.add(key);
                }
            }
            return keys;
        }
        Key key = of(value);
        return key == null ? List.of() : List.of(key);
    }

    public static boolean isArray(JsonNode doc, String path) {
        JsonNode value = Filter.valueAt(doc, path);
        return value != null && value.isArray();
    }

    /** Plus petite clé du type {@code tag}. */
    public static byte[] min(byte tag) {
        byte[] k = new byte[SIZE];
        k[0] = tag;
        return k;
    }

    /** Plus grande clé du type {@code tag}. */
    public static byte[] max(byte tag) {
        byte[] k = new byte[SIZE];
        Arrays.fill(k, (byte) 0xFF);
        k[0] = tag;
        return k;
    }

    /** Ordre des clés : comparaison octet par octet, non signée. */
    public static int compare(byte[] a, byte[] b) {
        return Arrays.compareUnsigned(a, b);
    }

    /** Forme lisible d'une clé, pour le débogage et les messages. */
    public static String describe(byte[] key) {
        return switch (key[0]) {
            case T_NULL -> "null";
            case T_BOOL -> key[1] == 0 ? "false" : "true";
            case T_NUMBER -> {
                long bits = 0;
                for (int i = 0; i < 8; i++) {
                    bits = (bits << 8) | (key[1 + i] & 0xFF);
                }
                bits = bits < 0 ? bits ^ Long.MIN_VALUE : ~bits;
                double d = Double.longBitsToDouble(bits);
                yield d == Math.rint(d) && Math.abs(d) < 1e15 ? Long.toString((long) d) : Double.toString(d);
            }
            case T_STRING -> {
                int len = VALUE_BYTES;
                while (len > 0 && key[len] == 0) {
                    len--;
                }
                yield '"' + new String(key, 1, len, StandardCharsets.UTF_8) + '"';
            }
            default -> String.format(Locale.ROOT, "?%02x", key[0]);
        };
    }

    /** Valeur canonique d'un scalaire, pour comparer deux valeurs d'un index unique (41 et 41.0 sont égales). */
    public static String canonical(JsonNode value) {
        if (value.isNumber()) {
            return "n" + value.decimalValue().stripTrailingZeros().toPlainString();
        }
        if (value.isTextual()) {
            return "s" + value.textValue();
        }
        return "o" + value;
    }

    private static boolean exactNumber(JsonNode value, double d) {
        if (Double.isInfinite(d)) {
            return false;
        }
        if (value.isIntegralNumber()) {
            return value.canConvertToLong() && Math.abs(value.longValue()) <= MAX_EXACT_LONG;
        }
        if (value.isDouble() || value.isFloat()) {
            return true;
        }
        return value.decimalValue().compareTo(new BigDecimal(d)) == 0;
    }

    private static boolean containsZero(byte[] bytes) {
        for (byte b : bytes) {
            if (b == 0) {
                return true;
            }
        }
        return false;
    }
}
