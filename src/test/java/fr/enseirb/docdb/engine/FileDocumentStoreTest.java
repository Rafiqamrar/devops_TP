package fr.enseirb.docdb.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.engine.storage.CorruptRecordException;
import fr.enseirb.docdb.engine.storage.RecordCodec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileDocumentStoreTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tmp;

    private FileDocumentStore store;

    @BeforeEach
    void openStore() {
        store = open(FsyncMode.BATCH);
    }

    @AfterEach
    void closeStore() {
        store.close();
    }

    // ------------------------------------------------------------------ 1. insert / findById

    @Test
    void insertThenFindByIdReturnsTheSameDocument() {
        ObjectNode doc = json("""
                {"_id":"1","Title":"Hello","Score":10,"Ratio":0.5,"Tags":["java","nio"],"owner":{"name":"bob"},"x":null}""");

        String id = store.insert(doc);

        assertThat(id).isEqualTo("1");
        ObjectNode found = store.findById("1").value().orElseThrow();
        assertThat(found.get("_v").asLong()).isEqualTo(1);
        found.remove("_v");
        assertThat(found).isEqualTo(doc);
    }

    @Test
    void insertGeneratesAUuidWhenIdIsMissing() {
        String id = store.insert(json("{\"a\":1}"));

        assertThat(UUID.fromString(id)).isNotNull();
        assertThat(store.findById(id).value()).hasValueSatisfying(d -> {
            assertThat(d.get("_id").asText()).isEqualTo(id);
            assertThat(d.get("a").asInt()).isEqualTo(1);
        });
    }

    @Test
    void findByIdOfAnUnknownIdIsEmpty() {
        store.insert(json("{\"_id\":\"1\"}"));

        assertThat(store.findById("nope").value()).isEmpty();
    }

    // ------------------------------------------------------------------ 2. update ($set) / replace

    @Test
    void updateMergesThePatchAndIncrementsTheVersion() {
        store.insert(json("{\"_id\":\"1\",\"Title\":\"old\",\"Score\":1,\"owner\":{\"name\":\"bob\"}}"));

        assertThat(store.update("1", json("{\"Score\":5,\"Body\":\"new\",\"owner.city\":\"Bordeaux\"}"))).isTrue();

        ObjectNode v2 = store.findById("1").value().orElseThrow();
        assertThat(v2).isEqualTo(json("""
                {"_id":"1","Title":"old","Score":5,"owner":{"name":"bob","city":"Bordeaux"},"Body":"new","_v":2}"""));

        assertThat(store.update("1", json("{\"$set\":{\"Score\":6}}"))).isTrue();
        ObjectNode v3 = store.findById("1").value().orElseThrow();
        assertThat(v3.get("Score").asInt()).isEqualTo(6);
        assertThat(v3.get("Title").asText()).isEqualTo("old");
        assertThat(v3.get("_v").asLong()).isEqualTo(3);
    }

    @Test
    void replaceSwapsTheWholeDocument() {
        store.insert(json("{\"_id\":\"1\",\"a\":1,\"b\":2}"));

        assertThat(store.replace("1", json("{\"c\":3}"))).isTrue();

        assertThat(store.findById("1").value()).contains(json("{\"_id\":\"1\",\"c\":3,\"_v\":2}"));
    }

    @Test
    void updateAndReplaceOfAMissingIdReturnFalse() {
        assertThat(store.update("ghost", json("{\"a\":1}"))).isFalse();
        assertThat(store.replace("ghost", json("{\"a\":1}"))).isFalse();
        assertThat(store.stats().totalLines()).isZero();
    }

    @Test
    void updateCannotChangeTheId() {
        store.insert(json("{\"_id\":\"1\",\"a\":1}"));

        assertThatThrownBy(() -> store.update("1", json("{\"_id\":\"2\"}"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.replace("1", json("{\"_id\":\"2\"}"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.update("1", json("{\"$inc\":{\"a\":1}}"))).isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ 3. delete + redémarrage

    @Test
    void deletedDocumentStaysDeletedAfterReopen() {
        store.insert(json("{\"_id\":\"1\",\"a\":1}"));
        store.insert(json("{\"_id\":\"2\",\"a\":2}"));

        assertThat(store.delete("1")).isTrue();
        assertThat(store.findById("1").value()).isEmpty();
        assertThat(store.delete("1")).isFalse();
        assertThat(store.update("1", json("{\"a\":9}"))).isFalse();

        reopen();

        assertThat(store.findById("1").value()).isEmpty();
        assertThat(store.findById("2").value()).isPresent();
        assertThat(store.find(Filter.all(), 0).value()).extracting(d -> d.get("_id").asText()).containsExactly("2");
    }

    @Test
    void reinsertingADeletedIdKeepsTheVersionMonotonic() {
        store.insert(json("{\"_id\":\"1\"}"));   // _v = 1
        store.delete("1");                       // _v = 2 (tombstone)
        reopen();                                // la table des versions est reconstruite depuis le fichier

        store.insert(json("{\"_id\":\"1\",\"back\":true}"));

        assertThat(store.findById("1").value().orElseThrow().get("_v").asLong()).isEqualTo(3);
    }

    // ------------------------------------------------------------------ 4. doublons

    @Test
    void insertingALiveIdThrows() {
        store.insert(json("{\"_id\":\"1\"}"));

        assertThatThrownBy(() -> store.insert(json("{\"_id\":\"1\"}"))).isInstanceOf(DuplicateIdException.class);

        reopen();
        assertThatThrownBy(() -> store.insert(json("{\"_id\":\"1\"}"))).isInstanceOf(DuplicateIdException.class);
    }

    @Test
    void insertManyIsRejectedAsAWholeOnDuplicates() {
        store.insert(json("{\"_id\":\"1\"}"));

        assertThatThrownBy(() -> store.insertMany(List.of(json("{\"_id\":\"5\"}"), json("{\"_id\":\"1\"}"))))
                .isInstanceOf(DuplicateIdException.class);
        assertThatThrownBy(() -> store.insertMany(List.of(json("{\"_id\":\"7\"}"), json("{\"_id\":\"7\"}"))))
                .isInstanceOf(DuplicateIdException.class);

        assertThat(store.stats().totalLines()).isEqualTo(1);
        assertThat(store.findById("5").value()).isEmpty();
    }

    @Test
    void insertManyWritesSeveralBatchesAndReturnsTheIds() {
        List<ObjectNode> docs = new ArrayList<>();
        for (int i = 0; i < 2_500; i++) {
            docs.add(json("{\"_id\":\"" + i + "\",\"n\":" + i + "}"));
        }

        List<String> ids = store.insertMany(docs);

        assertThat(ids).hasSize(2_500).startsWith("0", "1").endsWith("2499");
        assertThat(store.stats().liveDocs()).isEqualTo(2_500);
        assertThat(store.findById("1234").value().orElseThrow().get("n").asInt()).isEqualTo(1234);
    }

    // ------------------------------------------------------------------ 5. dernière ligne tronquée

    @Test
    void truncatedLastLineIsRemovedOnStartup() throws IOException {
        store.insert(json("{\"_id\":\"1\",\"a\":1}"));
        store.insert(json("{\"_id\":\"2\",\"a\":2}"));
        store.insert(json("{\"_id\":\"3\",\"a\":3}"));
        store.close();
        Path file = store.dataFile();
        long validSize = Files.size(file);
        // crash au milieu de l'écriture de la 4e ligne
        Files.write(file, "{\"op\":\"put\",\"_id\":\"4\",\"_v\":1,\"_ts\":1,\"doc\":{\"a\"".getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.APPEND);

        store = open(FsyncMode.BATCH);

        assertThat(Files.size(file)).isEqualTo(validSize);
        assertThat(store.find(Filter.all(), 0).value()).hasSize(3);
        store.insert(json("{\"_id\":\"4\",\"a\":4}"));
        reopen();
        assertThat(store.stats().liveDocs()).isEqualTo(4);
        assertThat(store.stats().corruptLines()).isZero();
    }

    // ------------------------------------------------------------------ 6. CRC faux

    @Test
    void lineWithABadCrcIsSkipped() throws IOException {
        store.insert(json("{\"_id\":\"1\",\"Score\":1}"));
        store.insert(json("{\"_id\":\"2\",\"Score\":2}"));
        store.insert(json("{\"_id\":\"3\",\"Score\":3}"));
        store.close();
        Path file = store.dataFile();
        List<String> lines = Files.readAllLines(file);
        assertThat(lines.get(1)).contains("\"Score\":2");
        lines.set(1, lines.get(1).replace("\"Score\":2", "\"Score\":9")); // le JSON reste valide, mais le CRC est faux
        Files.write(file, lines);

        store = open(FsyncMode.BATCH);

        assertThat(store.findById("2").value()).isEmpty();
        assertThat(store.findById("1").value()).isPresent();
        assertThat(store.findById("3").value()).isPresent();
        assertThat(store.find(Filter.parse("{\"Score\":{\"$gt\":0}}"), 0).value()).hasSize(2);
        CollectionStats stats = store.stats();
        assertThat(stats.corruptLines()).isEqualTo(1);
        assertThat(stats.liveDocs()).isEqualTo(2);
    }

    // ------------------------------------------------------------------ 7. compaction

    @Test
    void compactionKeepsResultsShrinksTheFileAndRemovesDeadLines() throws IOException {
        for (int i = 0; i < 100; i++) {
            store.insert(json("{\"_id\":\"" + i + "\",\"Score\":" + (i % 10) + ",\"pad\":\"" + "x".repeat(50) + "\"}"));
        }
        for (int i = 0; i < 30; i++) {
            store.update(String.valueOf(i), json("{\"Score\":" + (100 + i) + "}"));
        }
        for (int i = 80; i < 100; i++) {
            store.delete(String.valueOf(i));
        }
        Filter highScore = Filter.parse("{\"Score\":{\"$gt\":5}}");
        List<ObjectNode> allBefore = store.find(Filter.all(), 0).value();
        List<ObjectNode> highBefore = store.find(highScore, 0).value();
        Optional<ObjectNode> updatedBefore = store.findById("7").value();
        CollectionStats before = store.stats();
        assertThat(before.deadLines()).isEqualTo(30 + 20 + 20); // 30 anciennes versions, 20 puts supprimés, 20 tombstones

        CompactionReport report = store.compact();

        assertThat(report.linesBefore()).isEqualTo(150);
        assertThat(report.linesAfter()).isEqualTo(80);
        assertThat(report.bytesAfter()).isLessThan(report.bytesBefore());
        assertThat(Files.size(store.dataFile())).isEqualTo(report.bytesAfter());
        assertThat(Files.exists(store.dataFile().resolveSibling(FileDocumentStore.COMPACT_TMP_FILE))).isFalse();
        assertCompacted(allBefore, highBefore, updatedBefore, highScore);

        reopen();
        assertCompacted(allBefore, highBefore, updatedBefore, highScore);
        store.update("7", json("{\"Score\":0}"));
        assertThat(store.findById("7").value().orElseThrow().get("_v").asLong()).isEqualTo(3);
    }

    private void assertCompacted(List<ObjectNode> all, List<ObjectNode> high, Optional<ObjectNode> doc7, Filter highScore) {
        assertThat(store.find(Filter.all(), 0).value()).isEqualTo(all);
        assertThat(store.find(highScore, 0).value()).isEqualTo(high);
        assertThat(store.findById("7").value()).isEqualTo(doc7);
        assertThat(store.findById("85").value()).isEmpty();
        CollectionStats after = store.stats();
        assertThat(after.liveDocs()).isEqualTo(80);
        assertThat(after.totalLines()).isEqualTo(80);
        assertThat(after.deadLines()).isZero();
    }

    @Test
    void leftoverCompactionFileFromACrashIsIgnoredAndDeleted() throws IOException {
        store.insert(json("{\"_id\":\"1\"}"));
        store.close();
        Path leftover = store.dataFile().resolveSibling(FileDocumentStore.COMPACT_TMP_FILE);
        Files.writeString(leftover, "{\"op\":\"put\",\"_id\":\"half-writ");

        store = open(FsyncMode.BATCH);

        assertThat(leftover).doesNotExist();
        assertThat(store.stats().liveDocs()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ 8. concurrence

    @Test
    void parallelInsertsFromEightThreadsNeverInterleaveLines() throws Exception {
        int threads = 8;
        int perThread = 1_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads + 1);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            int thread = t;
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < perThread; i++) {
                    store.insert(json("{\"thread\":" + thread + ",\"i\":" + i + ",\"pad\":\"" + "y".repeat(200) + "\"}"));
                }
                return null;
            }));
        }
        // un lecteur concurrent : les lectures ne doivent jamais voir de ligne partielle
        futures.add(pool.submit(() -> {
            start.await();
            for (int i = 0; i < 20; i++) {
                assertThat(store.find(Filter.parse("{\"thread\":0}"), 0).stats().docsExamined()).isGreaterThanOrEqualTo(0);
            }
            return null;
        }));
        start.countDown();
        for (Future<?> f : futures) {
            f.get(60, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(store.stats().liveDocs()).isEqualTo(threads * perThread);
        assertThat(store.stats().corruptLines()).isZero();
        List<String> lines = Files.readAllLines(store.dataFile());
        assertThat(lines).hasSize(threads * perThread);
        RecordCodec codec = new RecordCodec(MAPPER);
        Set<String> ids = new HashSet<>();
        for (String line : lines) {
            assertThat(MAPPER.readTree(line).isObject()).isTrue();
            byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
            ids.add(decode(codec, bytes).id());
        }
        assertThat(ids).hasSize(threads * perThread);
    }

    // ------------------------------------------------------------------ 10. QueryStats

    @Test
    void collscanStatsCountEveryLineAndEveryByte() throws IOException {
        List<ObjectNode> docs = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            docs.add(json("{\"_id\":\"" + i + "\",\"Score\":" + i + "}"));
        }
        store.insertMany(docs);
        for (int i = 0; i < 10; i++) {
            store.update(String.valueOf(i), json("{\"Score\":-1}"));
        }
        long lines = 510;
        long fileSize = Files.size(store.dataFile());

        // sans index (forcé) : tout le fichier est lu, comme à l'étape 1
        QueryStats byId = store.find(Filter.parse("{\"_id\":\"42\"}"), FindOptions.collscan(0)).stats();
        QueryStats filtered = store.find(Filter.parse("{\"Score\":{\"$gt\":400}}"), 0).stats();

        assertThat(byId.plan()).isEqualTo("COLLSCAN");
        assertThat(byId.docsExamined()).isEqualTo(lines);
        assertThat(byId.bytesRead()).isEqualTo(fileSize);
        assertThat(byId.filesOpened()).isEqualTo(1);
        assertThat(byId.returned()).isEqualTo(1);
        assertThat(filtered.docsExamined()).isEqualTo(lines);
        assertThat(filtered.bytesRead()).isEqualTo(fileSize);
        assertThat(filtered.returned()).isEqualTo(99);
        assertThat(byId.format()).startsWith("[COLLSCAN] returned=1 bytesRead=" + fileSize + " docsExamined=510 filesOpened=1 time=");

        // avec l'index primaire : une dichotomie dans _id.idx, puis une seule ligne lue
        QueryStats indexed = store.findById("42").stats();
        assertThat(indexed.plan()).isEqualTo("IXSCAN");
        assertThat(indexed.index()).isEqualTo("_id");
        assertThat(indexed.docsExamined()).isEqualTo(1);
        assertThat(indexed.returned()).isEqualTo(1);
        assertThat(indexed.bytesRead()).isLessThan(fileSize / 20);
        assertThat(indexed.format()).startsWith("[IXSCAN] index=_id returned=1 bytesRead=");
    }

    @Test
    void findAppliesTheLimitAfterTheScan() {
        for (int i = 0; i < 20; i++) {
            store.insert(json("{\"_id\":\"" + i + "\",\"even\":" + (i % 2 == 0) + "}"));
        }

        Result<List<ObjectNode>> result = store.find(Filter.parse("{\"even\":true}"), 3);

        assertThat(result.value()).extracting(d -> d.get("_id").asText()).containsExactly("0", "2", "4");
        assertThat(result.stats().docsExamined()).isEqualTo(20);
    }

    @Test
    void findSeesOnlyTheLatestVersion() {
        store.insert(json("{\"_id\":\"1\",\"Score\":200}"));
        store.update("1", json("{\"Score\":5}"));         // ne correspond plus
        store.insert(json("{\"_id\":\"2\",\"Score\":1}"));
        store.update("2", json("{\"Score\":300}"));       // correspond désormais
        store.insert(json("{\"_id\":\"3\",\"Score\":150}"));
        store.delete("3");                                 // supprimé

        List<ObjectNode> result = store.find(Filter.parse("{\"Score\":{\"$gt\":100}}"), 0).value();

        assertThat(result).extracting(d -> d.get("_id").asText()).containsExactly("2");
        assertThat(result.get(0).get("_v").asLong()).isEqualTo(2);
    }

    // ------------------------------------------------------------------ durabilité

    @Test
    void fsyncAlwaysModePersistsEveryOperation() {
        store.close();
        store = open(FsyncMode.ALWAYS);
        store.insert(json("{\"_id\":\"1\",\"a\":1}"));
        store.update("1", json("{\"a\":2}"));
        store.insert(json("{\"_id\":\"2\"}"));
        store.delete("2");

        reopen();

        assertThat(store.findById("1").value()).contains(json("{\"_id\":\"1\",\"a\":2,\"_v\":2}"));
        assertThat(store.findById("2").value()).isEmpty();
        assertThat(store.stats()).isEqualTo(new CollectionStats(1, 4, 3, 0, store.stats().fileSizeBytes()));
    }

    @Test
    void closedStoreRejectsOperations() {
        store.close();

        assertThatThrownBy(() -> store.findById("1")).isInstanceOf(DocDbException.class);
        assertThatThrownBy(() -> store.insert(json("{}"))).isInstanceOf(DocDbException.class);
    }

    // ------------------------------------------------------------------ helpers

    private FileDocumentStore open(FsyncMode mode) {
        return FileDocumentStore.open("test", tmp.resolve("collections").resolve("test"), StoreOptions.of(mode), MAPPER);
    }

    private void reopen() {
        store.close();
        store = open(FsyncMode.BATCH);
    }

    private static fr.enseirb.docdb.engine.storage.LogRecord decode(RecordCodec codec, byte[] line) {
        try {
            return codec.decode(line, 0, line.length);
        } catch (CorruptRecordException e) {
            throw new AssertionError("ligne invalide : " + new String(line, StandardCharsets.UTF_8), e);
        }
    }

    static ObjectNode json(String text) {
        try {
            return (ObjectNode) MAPPER.readTree(text);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }
}
