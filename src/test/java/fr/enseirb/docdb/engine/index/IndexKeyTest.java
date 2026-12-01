package fr.enseirb.docdb.engine.index;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

class IndexKeyTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static byte[] key(JsonNode v) {
        return IndexKey.of(v).bytes();
    }

    @Test
    void byteOrderOfNumbersIsNumericOrder() {
        double[] values = {Double.NEGATIVE_INFINITY, -1e300, -41.5, -41, -1, -0.001, 0, 0.001, 1, 2.5, 41, 41.000001, 1e15, 1e300};
        for (int i = 0; i + 1 < values.length; i++) {
            assertThat(IndexKey.compare(key(DoubleNode.valueOf(values[i])), key(DoubleNode.valueOf(values[i + 1]))))
                    .as(values[i] + " < " + values[i + 1]).isNegative();
        }
        Random random = new Random(7);
        List<Long> longs = new ArrayList<>();
        for (int i = 0; i < 2_000; i++) {
            longs.add(random.nextLong(-1_000_000_000L, 1_000_000_000L));
        }
        for (int i = 0; i + 1 < longs.size(); i++) {
            long a = longs.get(i);
            long b = longs.get(i + 1);
            assertThat(Integer.signum(IndexKey.compare(key(LongNode.valueOf(a)), key(LongNode.valueOf(b)))))
                    .as(a + " vs " + b).isEqualTo(Long.signum(Long.compare(a, b)));
        }
    }

    @Test
    void intAndDoubleOfTheSameValueHaveTheSameKey() {
        assertThat(key(IntNode.valueOf(41))).isEqualTo(key(DoubleNode.valueOf(41.0)));
        assertThat(key(DoubleNode.valueOf(-0.0))).isEqualTo(key(IntNode.valueOf(0)));
        assertThat(IndexKey.of(IntNode.valueOf(41)).exact()).isTrue();
        assertThat(IndexKey.of(LongNode.valueOf((1L << 53) + 1)).exact()).isFalse();
    }

    @Test
    void stringsAreTruncatedTo15BytesAndMarkedInexact() {
        IndexKey.Key shortKey = IndexKey.of(TextNode.valueOf("java"));
        IndexKey.Key longA = IndexKey.of(TextNode.valueOf("Unlocking Android"));
        IndexKey.Key longB = IndexKey.of(TextNode.valueOf("Unlocking Android 2"));

        assertThat(shortKey.exact()).isTrue();
        assertThat(longA.exact()).isFalse();
        assertThat(longA.bytes()).isEqualTo(longB.bytes()); // même préfixe de 15 octets : il faudra relire le document
        assertThat(IndexKey.compare(key(TextNode.valueOf("abc")), key(TextNode.valueOf("abd")))).isNegative();
        assertThat(IndexKey.compare(key(TextNode.valueOf("ab")), key(TextNode.valueOf("abc")))).isNegative();
        assertThat(IndexKey.compare(key(TextNode.valueOf("2019-01-01")), key(TextNode.valueOf("2020-01-01")))).isNegative();
    }

    @Test
    void typesNeverInterleave() {
        byte[] nul = key(NullNode.instance);
        byte[] number = key(DoubleNode.valueOf(1e300));
        byte[] string = key(TextNode.valueOf(""));
        byte[] bool = key(BooleanNode.FALSE);
        assertThat(IndexKey.compare(nul, number)).isNegative();
        assertThat(IndexKey.compare(number, string)).isNegative();
        assertThat(IndexKey.compare(string, bool)).isNegative();
        assertThat(IndexKey.compare(IndexKey.max(IndexKey.T_NUMBER), string)).isNegative();
        assertThat(IndexKey.compare(IndexKey.min(IndexKey.T_STRING), string)).isLessThanOrEqualTo(0);
        assertThat(IndexKey.of(MAPPER.createObjectNode())).isNull();
    }

    @Test
    void arraysGiveOneKeyPerDistinctScalar() throws Exception {
        JsonNode doc = MAPPER.readTree("{\"Tags\":[\"java\",\"nio\",\"java\",{\"x\":1},[1]],\"empty\":[],\"n\":5}");

        assertThat(IndexKey.keysOf(doc, "Tags")).extracting(k -> IndexKey.describe(k.bytes())).containsExactly("\"java\"", "\"nio\"");
        assertThat(IndexKey.keysOf(doc, "empty")).isEmpty();
        assertThat(IndexKey.keysOf(doc, "missing")).extracting(k -> IndexKey.describe(k.bytes())).containsExactly("null");
        assertThat(IndexKey.describe(IndexKey.keysOf(doc, "n").get(0).bytes())).isEqualTo("5");
    }
}
