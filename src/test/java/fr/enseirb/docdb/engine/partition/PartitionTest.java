package fr.enseirb.docdb.engine.partition;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import fr.enseirb.docdb.engine.DocumentStore;
import fr.enseirb.docdb.engine.DuplicateIdException;
import fr.enseirb.docdb.engine.FileDocumentStore;
import fr.enseirb.docdb.engine.Filter;
import fr.enseirb.docdb.engine.FindOptions;
import fr.enseirb.docdb.engine.FsyncMode;
import fr.enseirb.docdb.engine.QueryStats;
import fr.enseirb.docdb.engine.Result;
import fr.enseirb.docdb.engine.StoreOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Étape 3 : le partitionnement (stratégies, pruning, scatter-gather, index global, déplacement). */
class PartitionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final StoreOptions OPTIONS = StoreOptions.of(FsyncMode.BATCH);

    @TempDir
    Path tmp;

    private final List<DocumentStore> opened = new ArrayList<>();

    @AfterEach
    void closeAll() {
        opened.forEach(DocumentStore::close);
    }

    // ------------------------------------------------------------------ test de propriété

    /** Mêmes résultats avec 1 fichier et avec 8 partitions, sur un jeu de requêtes aléatoires. */
    @Test
    void oneFileAndEightPartitionsGiveTheSameResults() {
        DocumentStore plain = track(FileDocumentStore.open("plain", tmp.resolve("plain"), OPTIONS, MAPPER));
        PartitionedCollection parts = create("parts", new HashStrategy("OwnerUserId", 8));
        plain.createIndex("Score", false);
        parts.createIndex("Score", false);
        Random random = new Random(3);
        for (int i = 0; i < 400; i++) {
            ObjectNode doc = randomDoc(random, "d" + i);
            plain.insert(doc);
            parts.insert(doc);
        }
        for (int i = 0; i < 150; i++) {
            String id = "d" + random.nextInt(400);
            ObjectNode patch = random.nextBoolean()
                    ? json("{\"OwnerUserId\":" + (1 + random.nextInt(40)) + "}")   // change de partition
                    : json("{\"Score\":" + random.nextInt(200) + "}");
            assertThat(parts.update(id, patch)).isEqualTo(plain.update(id, patch));
        }
        for (int i = 0; i < 20; i++) {
            String id = "d" + random.nextInt(400);
            ObjectNode doc = randomDoc(random, null);
            assertThat(parts.replace(id, doc)).isEqualTo(plain.replace(id, doc));
        }
        for (int i = 0; i < 50; i++) {
            String id = "d" + random.nextInt(400);
            assertThat(parts.delete(id)).isEqualTo(plain.delete(id));
        }

        assertSameResults(plain, parts, random);
        parts.close();
        opened.remove(parts);
        parts = track(PartitionedCollection.open("parts", tmp.resolve("parts"), OPTIONS, MAPPER));
        assertSameResults(plain, parts, random);
        parts.compact();
        assertSameResults(plain, parts, random);
        assertThat(parts.stats().liveDocs()).isEqualTo(plain.stats().liveDocs());
    }

    private void assertSameResults(DocumentStore plain, DocumentStore parts, Random random) {
        for (int q = 0; q < 100; q++) {
            Filter filter = randomFilter(random);
            assertThat(sortedIds(parts.find(filter, 0))).as(filter.toString()).isEqualTo(sortedIds(plain.find(filter, 0)));
            int limit = 1 + random.nextInt(4);
            List<String> limited = sortedIds(parts.find(filter, limit));
            assertThat(limited).hasSize(Math.min(limit, plain.find(filter, 0).value().size()));
            assertThat(sortedIds(plain.find(filter, 0))).containsAll(limited);
        }
        for (int i = 0; i < 400; i += 7) {
            assertThat(parts.findById("d" + i).value()).isEqualTo(plain.findById("d" + i).value());
        }
    }

    private static ObjectNode randomDoc(Random r, String id) {
        ObjectNode doc = MAPPER.createObjectNode();
        if (id != null) {
            doc.put("_id", id);
        }
        if (r.nextInt(10) > 0) {
            doc.put("OwnerUserId", 1 + r.nextInt(40));   // sinon : partition p_null
        }
        doc.put("Score", r.nextInt(200));
        doc.put("CreationDate", (2010 + r.nextInt(5)) + "-0" + (1 + r.nextInt(9)) + "-15T10:00:00");
        return doc;
    }

    private static Filter randomFilter(Random r) {
        int owner = 1 + r.nextInt(40);
        int score = r.nextInt(200);
        return Filter.parse(switch (r.nextInt(8)) {
            case 0 -> "{\"OwnerUserId\":" + owner + "}";
            case 1 -> "{\"OwnerUserId\":{\"$in\":[" + owner + "," + (owner + 1) + "]}}";
            case 2 -> "{\"OwnerUserId\":null}";
            case 3 -> "{\"OwnerUserId\":{\"$gt\":" + owner + "}}";
            case 4 -> "{\"Score\":{\"$gt\":" + score + "}}";
            case 5 -> "{\"OwnerUserId\":" + owner + ",\"Score\":{\"$lt\":" + score + "}}";
            case 6 -> "{\"_id\":\"d" + r.nextInt(400) + "\"}";
            default -> "{}";
        });
    }

    // ------------------------------------------------------------------ explain, pruning

    @Test
    void explainShowsOnePartitionOnTheKeyAndAllWithoutIt() {
        PartitionedCollection parts = create("parts", new HashStrategy("OwnerUserId", 8));
        List<ObjectNode> docs = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            docs.add(json("{\"_id\":\"" + i + "\",\"OwnerUserId\":" + (i % 100) + ",\"Score\":" + i + "}"));
        }
        docs.add(json("{\"_id\":\"anonymous\",\"Score\":5}"));
        parts.insertMany(docs);

        QueryStats onKey = parts.find(Filter.parse("{\"OwnerUserId\":41}"), 0).stats();
        QueryStats withoutKey = parts.find(Filter.parse("{\"Score\":{\"$gt\":990}}"), 0).stats();
        QueryStats nullKey = parts.find(Filter.parse("{\"OwnerUserId\":null}"), 0).stats();

        assertThat(onKey.partitions()).containsExactly(parts.strategy().partitionFor(IntNode.valueOf(41)));
        assertThat(onKey.returned()).isEqualTo(10);
        assertThat(onKey.partitionsTotal()).isEqualTo(9);
        assertThat(onKey.format()).contains("partitions=1/9");
        assertThat(withoutKey.partitions()).hasSize(9);
        assertThat(withoutKey.returned()).isEqualTo(9);
        assertThat(nullKey.partitions()).containsExactly(PartitionStrategy.NULL_PARTITION);
        assertThat(onKey.docsExamined()).isLessThan(withoutKey.docsExamined() / 4);
    }

    @Test
    void findByIdUsesTheGlobalIndexAndReadsOnePartition() {
        PartitionedCollection parts = create("parts", new HashStrategy("OwnerUserId", 8));
        for (int i = 0; i < 200; i++) {
            parts.insert(json("{\"_id\":\"" + i + "\",\"OwnerUserId\":" + i + "}"));
        }

        Result<Optional<ObjectNode>> found = parts.findById("42");
        QueryStats byFilter = parts.find(Filter.eq("_id", TextNode.valueOf("42")), 0).stats();
        QueryStats scanned = parts.find(Filter.eq("_id", TextNode.valueOf("42")), FindOptions.collscan(0)).stats();

        assertThat(found.value().orElseThrow().get("OwnerUserId").asInt()).isEqualTo(42);
        assertThat(found.stats().partitions()).hasSize(1);
        assertThat(byFilter.partitions()).hasSize(1);
        assertThat(scanned.partitions()).hasSize(8); // sans index : toutes les partitions (pas de p_null ici)
        assertThat(parts.findById("nope").value()).isEmpty();
        assertThat(parts.findById("nope").stats().partitions()).isEmpty();
    }

    // ------------------------------------------------------------------ changement de partition

    @Test
    void updateThatChangesTheKeyMovesTheDocumentWithoutDuplicate() {
        PartitionedCollection parts = create("parts", new HashStrategy("OwnerUserId", 8));
        int[] keys = twoKeysInDifferentPartitions(parts.strategy());
        parts.insert(json("{\"_id\":\"1\",\"OwnerUserId\":" + keys[0] + ",\"Title\":\"hello\"}"));
        String before = parts.findById("1").stats().partitions().get(0);

        assertThat(parts.update("1", json("{\"OwnerUserId\":" + keys[1] + "}"))).isTrue();

        Result<Optional<ObjectNode>> moved = parts.findById("1");
        assertThat(moved.value().orElseThrow().get("OwnerUserId").asInt()).isEqualTo(keys[1]);
        assertThat(moved.value().get().get("Title").asText()).isEqualTo("hello");
        assertThat(moved.value().get().get("_v").asInt()).isEqualTo(2);
        assertThat(moved.stats().partitions()).doesNotContain(before);
        assertThat(parts.find(Filter.eq("_id", TextNode.valueOf("1")), FindOptions.collscan(0)).value()).hasSize(1);
        assertThat(parts.find(Filter.parse("{\"OwnerUserId\":" + keys[0] + "}"), 0).value()).isEmpty();
        assertThat(parts.stats().liveDocs()).isEqualTo(1);

        assertThat(parts.replace("1", json("{\"OwnerUserId\":" + keys[0] + "}"))).isTrue(); // et retour
        assertThat(parts.findById("1").value().orElseThrow().get("_v").asInt()).isEqualTo(3);
        assertThat(parts.findById("1").stats().partitions()).containsExactly(before);
        assertThat(parts.delete("1")).isTrue();
        assertThat(parts.find(Filter.all(), 0).value()).isEmpty();
    }

    @Test
    void anInterruptedMoveKeepsTheNewestCopyAndIsCleanedOnTheNextWrite() {
        PartitionedCollection parts = create("parts", new HashStrategy("OwnerUserId", 8));
        int[] keys = twoKeysInDifferentPartitions(parts.strategy());
        String p = parts.strategy().partitionFor(IntNode.valueOf(keys[0]));
        String q = parts.strategy().partitionFor(IntNode.valueOf(keys[1]));
        parts.insert(json("{\"_id\":\"x\",\"OwnerUserId\":" + keys[0] + "}"));
        parts.close();
        opened.remove(parts);
        Path dir = tmp.resolve("parts");
        // crash simulé après les étapes 1 et 2 du déplacement : nouvelle copie écrite, ancienne pas encore supprimée
        try (FileDocumentStore target = FileDocumentStore.open(q, dir.resolve(q), OPTIONS, MAPPER);
             FileDocumentStore routing = FileDocumentStore.open("r", dir.resolve(PartitionedCollection.ROUTING_DIR), OPTIONS, MAPPER)) {
            routing.replace("x", json("{\"p\":\"" + q + "\",\"from\":\"" + p + "\"}"));
            target.putVersion("x", json("{\"OwnerUserId\":" + keys[1] + "}"), 2);
        }

        parts = track(PartitionedCollection.open("parts", dir, OPTIONS, MAPPER));

        assertThat(parts.find(Filter.all(), 0).value()).hasSize(1).first()
                .satisfies(d -> assertThat(d.get("OwnerUserId").asInt()).isEqualTo(keys[1]));
        assertThat(parts.findById("x").value().orElseThrow().get("_v").asInt()).isEqualTo(2);
        assertThat(parts.stats().liveDocs()).isEqualTo(2); // la copie restante existe encore sur le disque
        parts.update("x", json("{\"Score\":1}"));
        assertThat(parts.stats().liveDocs()).isEqualTo(1); // nettoyée par l'écriture suivante
        assertThat(parts.findById("x").value().orElseThrow().get("Score").asInt()).isEqualTo(1);
    }

    @Test
    void aMoveInterruptedBeforeTheNewCopyStillFindsTheOldOne() {
        PartitionedCollection parts = create("parts", new HashStrategy("OwnerUserId", 8));
        int[] keys = twoKeysInDifferentPartitions(parts.strategy());
        String p = parts.strategy().partitionFor(IntNode.valueOf(keys[0]));
        String q = parts.strategy().partitionFor(IntNode.valueOf(keys[1]));
        parts.insert(json("{\"_id\":\"x\",\"OwnerUserId\":" + keys[0] + "}"));
        parts.close();
        opened.remove(parts);
        Path dir = tmp.resolve("parts");
        try (FileDocumentStore routing = FileDocumentStore.open("r", dir.resolve(PartitionedCollection.ROUTING_DIR), OPTIONS, MAPPER)) {
            routing.replace("x", json("{\"p\":\"" + q + "\",\"from\":\"" + p + "\"}")); // étape 1 seulement
        }

        PartitionedCollection reopened = track(PartitionedCollection.open("parts", dir, OPTIONS, MAPPER));

        assertThat(reopened.findById("x").value().orElseThrow().get("OwnerUserId").asInt()).isEqualTo(keys[0]);
        assertThatThrownBy(() -> reopened.insert(json("{\"_id\":\"x\",\"OwnerUserId\":1}"))).isInstanceOf(DuplicateIdException.class);
        assertThat(reopened.delete("x")).isTrue();
        assertThat(reopened.findById("x").value()).isEmpty();
    }

    // ------------------------------------------------------------------ index global, index secondaires

    @Test
    void idsAreUniqueAcrossPartitions() {
        PartitionedCollection parts = create("parts", new HashStrategy("OwnerUserId", 8));
        int[] keys = twoKeysInDifferentPartitions(parts.strategy());
        parts.insert(json("{\"_id\":\"1\",\"OwnerUserId\":" + keys[0] + "}"));

        assertThatThrownBy(() -> parts.insert(json("{\"_id\":\"1\",\"OwnerUserId\":" + keys[1] + "}")))
                .isInstanceOf(DuplicateIdException.class);
        assertThatThrownBy(() -> parts.insertMany(List.of(json("{\"_id\":\"2\",\"OwnerUserId\":1}"),
                json("{\"_id\":\"1\",\"OwnerUserId\":2}")))).isInstanceOf(DuplicateIdException.class);
        assertThat(parts.findById("2").value()).isEmpty();

        parts.delete("1");
        parts.insert(json("{\"_id\":\"1\",\"OwnerUserId\":" + keys[1] + "}")); // libéré par le delete
        assertThat(parts.findById("1").value()).isPresent();
    }

    @Test
    void indexesAreCreatedInEveryPartitionIncludingNewOnes() {
        PartitionedCollection parts = create("parts", new HashStrategy("OwnerUserId", 4));
        parts.insert(json("{\"_id\":\"a\",\"OwnerUserId\":1,\"Score\":10}"));
        assertThat(parts.createIndex("Score", false)).isTrue();
        assertThat(parts.createIndex("Score", false)).isFalse();
        assertThatThrownBy(() -> parts.createIndex("Title", true)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("MongoDB");
        for (int i = 2; i < 40; i++) {                       // remplit les autres partitions, créées après l'index
            parts.insert(json("{\"_id\":\"" + i + "\",\"OwnerUserId\":" + i + ",\"Score\":" + (i * 10) + ",\"pad\":\"" + "p".repeat(80) + "\"}"));
        }

        QueryStats stats = parts.find(Filter.parse("{\"Score\":{\"$gt\":380}}"), FindOptions.hint("Score", 0)).stats();

        assertThat(stats.plan()).isEqualTo("IXSCAN");
        assertThat(stats.partitions()).hasSize(4);
        assertThat(parts.indexes()).extracting(i -> i.field()).containsExactly("_id", "Score");
        assertThat(parts.dropIndex("Score")).isTrue();
        assertThat(parts.find(Filter.parse("{\"Score\":{\"$gt\":380}}"), 0).stats().plan()).isEqualTo("COLLSCAN");
    }

    // ------------------------------------------------------------------ stratégies

    @Test
    void hashSpreadsKeysEvenly() {
        PartitionedCollection parts = create("parts", new HashStrategy("OwnerUserId", 8));
        List<ObjectNode> docs = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) {
            docs.add(json("{\"_id\":\"" + i + "\",\"OwnerUserId\":" + i + "}"));
        }
        parts.insertMany(docs);

        List<PartitionInfo> stats = parts.partitionStats();

        assertThat(stats).hasSize(8);
        long min = stats.stream().mapToLong(PartitionInfo::liveDocs).min().orElseThrow();
        long max = stats.stream().mapToLong(PartitionInfo::liveDocs).max().orElseThrow();
        assertThat((double) (max - min) / max).as("écart entre la plus grosse et la plus petite partition").isLessThan(0.20);
        // stable : 41 et 41.0 sont la même clé
        assertThat(parts.strategy().partitionFor(IntNode.valueOf(41)))
                .isEqualTo(parts.strategy().partitionFor(com.fasterxml.jackson.databind.node.DoubleNode.valueOf(41.0)));
    }

    @Test
    void rangeStrategyReadsOnlyThePartitionsOfTheRange() {
        PartitionedCollection parts = create("years", new RangeStrategy("CreationDate",
                List.of(TextNode.valueOf("2011"), TextNode.valueOf("2012"), TextNode.valueOf("2013"), TextNode.valueOf("2014"))));
        for (int i = 0; i < 500; i++) {
            parts.insert(json("{\"_id\":\"" + i + "\",\"CreationDate\":\"" + (2010 + i % 5) + "-06-01T12:00:00\"}"));
        }
        parts.insert(json("{\"_id\":\"nodate\"}"));

        Result<List<ObjectNode>> in2012 = parts.find(Filter.parse("{\"CreationDate\":{\"$gte\":\"2012\",\"$lt\":\"2013\"}}"), 0);
        QueryStats before2013 = parts.find(Filter.parse("{\"CreationDate\":{\"$lt\":\"2013\"}}"), 0).stats();
        QueryStats day = parts.find(Filter.parse("{\"CreationDate\":\"2014-06-01T12:00:00\"}"), 0).stats();

        assertThat(in2012.value()).hasSize(100);
        assertThat(in2012.stats().partitions()).containsExactly("p_2012");
        assertThat(before2013.partitions()).containsExactly("p_min", "p_2011", "p_2012"); // « < 2013 » n'ouvre pas p_2013
        assertThat(day.partitions()).containsExactly("p_2014");
        assertThat(parts.partitionStats()).extracting(PartitionInfo::partition)
                .containsExactly("p_min", "p_2011", "p_2012", "p_2013", "p_2014", "p_null");
        assertThatThrownBy(() -> parts.insert(json("{\"_id\":\"bad\",\"CreationDate\":2012}")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("comparable");
    }

    @Test
    void valueStrategyHasOnePartitionPerValue() {
        PartitionedCollection parts = create("types", new ValueStrategy("PostTypeId"));
        for (int i = 0; i < 30; i++) {
            parts.insert(json("{\"_id\":\"" + i + "\",\"PostTypeId\":" + (i % 3 == 0 ? 1 : 2) + "}"));
        }
        parts.insert(json("{\"_id\":\"x\"}"));

        assertThat(parts.partitionStats()).extracting(PartitionInfo::partition).containsExactly("v_1", "v_2", "p_null");
        assertThat(parts.partitionStats()).extracting(PartitionInfo::liveDocs).containsExactly(10L, 20L, 1L);
        assertThat(parts.find(Filter.parse("{\"PostTypeId\":1}"), 0).stats().partitions()).containsExactly("v_1");
        assertThat(parts.find(Filter.parse("{\"PostTypeId\":{\"$gt\":0}}"), 0).stats().partitions()).hasSize(3);
    }

    @Test
    void invalidKeysAndStrategiesAreRejected() {
        PartitionedCollection parts = create("parts", new HashStrategy("OwnerUserId", 8));
        assertThatThrownBy(() -> parts.insert(json("{\"OwnerUserId\":[1,2]}"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HashStrategy("_id", 8)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HashStrategy("OwnerUserId", 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RangeStrategy("d", List.of(TextNode.valueOf("2012"), TextNode.valueOf("2011"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PartitionedCollection.create("parts", tmp.resolve("parts"), new ValueStrategy("x"), OPTIONS, MAPPER))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("existe déjà");
    }

    @Test
    void murmur3MatchesTheReferenceImplementation() {
        assertThat(Murmur3.hash32(new byte[0], 0)).isZero();
        assertThat(Murmur3.hash32("hello".getBytes(StandardCharsets.UTF_8), 0)).isEqualTo(0x248bfa47);
        assertThat(Murmur3.hash32("The quick brown fox jumps over the lazy dog".getBytes(StandardCharsets.UTF_8), 0))
                .isEqualTo(0x2e4ff723);
    }

    // ------------------------------------------------------------------ helpers

    private PartitionedCollection create(String name, PartitionStrategy strategy) {
        return track(PartitionedCollection.create(name, tmp.resolve(name), strategy, OPTIONS, MAPPER));
    }

    private <T extends DocumentStore> T track(T store) {
        opened.add(store);
        return store;
    }

    /** Deux valeurs de clé qui tombent dans deux partitions différentes. */
    private static int[] twoKeysInDifferentPartitions(PartitionStrategy strategy) {
        String first = strategy.partitionFor(IntNode.valueOf(1));
        for (int k = 2; k < 1000; k++) {
            if (!strategy.partitionFor(IntNode.valueOf(k)).equals(first)) {
                return new int[]{1, k};
            }
        }
        throw new AssertionError("aucune paire de partitions");
    }

    private static List<String> sortedIds(Result<List<ObjectNode>> result) {
        return result.value().stream().map(d -> d.get("_id").asText()).sorted(Comparator.naturalOrder()).toList();
    }

    private static ObjectNode json(String text) {
        try {
            return (ObjectNode) MAPPER.readTree(text);
        } catch (Exception e) {
            throw new IllegalArgumentException(text, e);
        }
    }
}
