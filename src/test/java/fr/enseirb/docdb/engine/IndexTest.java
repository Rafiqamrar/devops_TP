package fr.enseirb.docdb.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static fr.enseirb.docdb.engine.FileDocumentStoreTest.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Étape 2 : les index (fichier trié + journal + memtable), le planificateur et explain. */
class IndexTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String[] TAGS = {"java", "nio", "spring", "docker", "k8s", "json", "index"};
    private static final String LONG_PREFIX = "Unlocking Android — chapter ";

    @TempDir
    Path tmp;

    private FileDocumentStore store;
    private StoreOptions options = StoreOptions.of(FsyncMode.BATCH);

    @AfterEach
    void close() {
        if (store != null) {
            store.close();
        }
    }

    // ------------------------------------------------------------------ test de propriété

    /** Mêmes résultats avec et sans index sur 100 requêtes aléatoires, à chaque étape de la vie de la collection. */
    @Test
    void indexedAndCollscanResultsAreIdenticalOnRandomQueries() {
        options = options.withIndexLogThreshold(64); // beaucoup de fusions journal → fichier trié
        store = open();
        store.createIndex("OwnerUserId", false);
        store.createIndex("Score", false);
        store.createIndex("Tags", false);
        store.createIndex("Title", false);
        store.createIndex("owner.name", false);
        Random random = new Random(42);
        for (int i = 0; i < 400; i++) {
            store.insert(randomDoc(random, "d" + i));
        }
        for (int i = 0; i < 150; i++) {
            store.update("d" + random.nextInt(400), randomPatch(random));
        }
        for (int i = 0; i < 30; i++) {
            store.replace("d" + random.nextInt(400), randomDoc(random, null));
        }
        for (int i = 0; i < 60; i++) {
            store.delete("d" + random.nextInt(400));
        }
        for (int i = 0; i < 20; i++) {
            String id = "d" + random.nextInt(400);
            if (store.findById(id).value().isEmpty()) {
                store.insert(randomDoc(random, id));
            }
        }

        assertSameResults(random, "après les écritures");
        reopen();
        assertSameResults(random, "après réouverture (relecture des journaux)");
        store.checkpoint();
        assertSameResults(random, "après fusion des journaux");
        store.compact();
        assertSameResults(random, "après compaction (index reconstruits)");
    }

    private void assertSameResults(Random random, String when) {
        int ixscans = 0;
        int forced = 0;
        for (int q = 0; q < 100; q++) {
            Query query = randomQuery(random);
            int limit = random.nextInt(4) == 0 ? 1 + random.nextInt(5) : 0;
            Result<List<ObjectNode>> scanned = store.find(query.filter(), FindOptions.collscan(limit));
            Result<List<ObjectNode>> planned = store.find(query.filter(), FindOptions.limit(limit));
            assertThat(scanned.stats().plan()).isEqualTo("COLLSCAN");
            assertThat(planned.value()).as(when + " : " + query.filter() + " limit " + limit).isEqualTo(scanned.value());
            if (planned.stats().plan().equals("IXSCAN")) {
                ixscans++;
                assertThat(planned.stats().docsExamined()).isLessThanOrEqualTo(scanned.stats().docsExamined());
            }
            if (query.field() != null) { // l'index forcé, même quand le planificateur préférerait un COLLSCAN
                Result<List<ObjectNode>> indexed = store.find(query.filter(), FindOptions.hint(query.field(), limit));
                assertThat(indexed.stats().plan()).isEqualTo("IXSCAN");
                assertThat(indexed.value()).as(when + " (index " + query.field() + ") : " + query.filter()).isEqualTo(scanned.value());
                forced++;
            }
        }
        assertThat(ixscans).as("le planificateur doit utiliser les index (" + when + ")").isGreaterThan(30);
        assertThat(forced).isGreaterThan(80);
    }

    /** Un filtre aléatoire et le champ indexé qu'il peut utiliser ({@code null} pour $ne). */
    private record Query(Filter filter, String field) {
    }

    private static ObjectNode randomDoc(Random r, String id) {
        ObjectNode doc = MAPPER.createObjectNode();
        if (id != null) {
            doc.put("_id", id);
        }
        switch (r.nextInt(10)) {
            case 0 -> { /* pas d'OwnerUserId (compte supprimé) */ }
            case 1 -> doc.putNull("OwnerUserId");
            default -> doc.put("OwnerUserId", 1 + r.nextInt(25));
        }
        if (r.nextInt(5) == 0) {
            doc.put("Score", r.nextInt(200) - 50 + 0.5);
        } else {
            doc.put("Score", r.nextInt(200) - 50);
        }
        if (r.nextInt(6) != 0) {
            ArrayNode tags = doc.putArray("Tags");
            for (int t = r.nextInt(4); t > 0; t--) {
                tags.add(TAGS[r.nextInt(TAGS.length)]);
            }
        }
        doc.put("Title", r.nextBoolean() ? LONG_PREFIX + r.nextInt(30) : "t" + r.nextInt(30));
        if (r.nextBoolean()) {
            doc.putObject("owner").put("name", "user" + r.nextInt(8));
        }
        doc.put("pad", "x".repeat(r.nextInt(80)));
        return doc;
    }

    private static ObjectNode randomPatch(Random r) {
        return switch (r.nextInt(4)) {
            case 0 -> json("{\"Score\":" + (r.nextInt(200) - 50) + "}");
            case 1 -> json("{\"OwnerUserId\":" + (1 + r.nextInt(25)) + "}");
            case 2 -> json("{\"Tags\":[\"" + TAGS[r.nextInt(TAGS.length)] + "\"]}");
            default -> json("{\"pad\":\"changed\"}"); // ne touche aucun champ indexé : seul l'offset change
        };
    }

    private static Query randomQuery(Random r) {
        int a = r.nextInt(200) - 50;
        int b = a + r.nextInt(60);
        String tag = TAGS[r.nextInt(TAGS.length)];
        String title = LONG_PREFIX + r.nextInt(30);
        int owner = 1 + r.nextInt(25);
        return switch (r.nextInt(16)) {
            case 0 -> query("{\"OwnerUserId\":" + owner + "}", "OwnerUserId");
            case 1 -> query("{\"OwnerUserId\":null}", "OwnerUserId");
            case 2 -> query("{\"Score\":{\"$gt\":" + a + "}}", "Score");
            case 3 -> query("{\"Score\":{\"$gte\":" + a + ",\"$lt\":" + b + "}}", "Score");
            case 4 -> query("{\"Score\":{\"$lte\":" + a + ".5}}", "Score");
            case 5 -> query("{\"Score\":{\"$in\":[" + a + "," + b + "," + (a + 1) + ".5]}}", "Score");
            case 6 -> query("{\"Tags\":\"" + tag + "\"}", "Tags");
            case 7 -> query("{\"Tags\":{\"$in\":[\"" + tag + "\",\"k8s\"]}}", "Tags");
            case 8 -> query("{\"Tags\":{\"$gt\":\"j\",\"$lt\":\"o\"}}", "Tags");
            case 9 -> query("{\"Title\":\"" + title + "\"}", "Title");
            case 10 -> query("{\"Title\":{\"$gte\":\"" + title + "\"}}", "Title");
            case 11 -> query("{\"OwnerUserId\":" + owner + ",\"Score\":{\"$gt\":" + a + "}}", r.nextBoolean() ? "OwnerUserId" : "Score");
            case 12 -> query("{\"owner.name\":\"user" + r.nextInt(8) + "\"}", "owner.name");
            case 13 -> query("{\"Score\":{\"$gt\":" + b + ",\"$lt\":" + a + "}}", "Score"); // plage vide
            case 14 -> query("{\"_id\":\"d" + r.nextInt(400) + "\"}", "_id");
            default -> query("{\"Score\":{\"$ne\":" + a + "}}", null); // $ne : pas d'index possible
        };
    }

    private static Query query(String filter, String field) {
        return new Query(Filter.parse(filter), field);
    }

    // ------------------------------------------------------------------ tests de la spec

    @Test
    void updatingTheIndexedFieldMovesTheDocumentInTheIndex() {
        store = open();
        store.createIndex("OwnerUserId", false);
        store.insert(json("{\"_id\":\"1\",\"OwnerUserId\":41}"));
        store.insert(json("{\"_id\":\"2\",\"OwnerUserId\":41}"));
        insertFillers(20);

        store.update("1", json("{\"OwnerUserId\":7}"));

        assertThat(ids(store.find(Filter.parse("{\"OwnerUserId\":41}"), 0))).containsExactly("2");
        assertThat(ids(store.find(Filter.parse("{\"OwnerUserId\":7}"), 0))).containsExactly("1");
        reopen();
        assertThat(ids(store.find(Filter.parse("{\"OwnerUserId\":41}"), 0))).containsExactly("2");
        assertThat(store.find(Filter.parse("{\"OwnerUserId\":7}"), 0).stats().plan()).isEqualTo("IXSCAN");
    }

    @Test
    void deletedDocumentIsNoLongerFoundThroughTheIndex() {
        store = open();
        store.createIndex("OwnerUserId", false);
        store.insert(json("{\"_id\":\"1\",\"OwnerUserId\":41}"));
        store.delete("1");

        Result<List<ObjectNode>> found = store.find(Filter.parse("{\"OwnerUserId\":41}"), 0);

        assertThat(found.value()).isEmpty();
        assertThat(found.stats().docsExamined()).isZero(); // l'entrée est morte : aucune ligne relue
        assertThat(store.findById("1").value()).isEmpty();
    }

    @Test
    void uniqueIndexRefusesDuplicates() {
        store = open();
        store.insert(json("{\"_id\":\"1\",\"isbn\":\"1933988673\"}"));
        store.insert(json("{\"_id\":\"2\",\"isbn\":\"1884777686\"}"));
        store.insert(json("{\"_id\":\"3\"}"));                       // sans le champ : pas contraint
        store.insert(json("{\"_id\":\"4\"}"));
        assertThat(store.createIndex("isbn", true)).isTrue();

        assertThatThrownBy(() -> store.insert(json("{\"_id\":\"5\",\"isbn\":\"1933988673\"}")))
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("isbn").hasMessageContaining("document 1");
        assertThatThrownBy(() -> store.update("2", json("{\"isbn\":\"1933988673\"}"))).isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> store.insertMany(List.of(json("{\"_id\":\"6\",\"isbn\":\"x\"}"), json("{\"_id\":\"7\",\"isbn\":\"x\"}"))))
                .isInstanceOf(DuplicateKeyException.class);
        assertThat(store.stats().totalLines()).isEqualTo(4); // rien n'a été écrit

        assertThat(store.update("1", json("{\"isbn\":\"1933988673\",\"title\":\"same isbn\"}"))).isTrue(); // sa propre valeur
        store.delete("1");
        store.insert(json("{\"_id\":\"8\",\"isbn\":\"1933988673\"}")); // libérée par le delete
    }

    @Test
    void uniqueIndexCannotBeCreatedOverExistingDuplicates() {
        store = open();
        store.insert(json("{\"_id\":\"18\",\"isbn\":\"1884777686\"}"));
        store.insert(json("{\"_id\":\"20\",\"isbn\":\"1884777686\"}"));

        assertThatThrownBy(() -> store.createIndex("isbn", true))
                .isInstanceOf(DuplicateKeyException.class).hasMessageContaining("18 et 20");
        assertThat(store.indexes()).extracting(IndexInfo::field).containsExactly("_id");
        assertThat(store.createIndex("isbn", false)).isTrue();
    }

    @Test
    void deletingTheIndexFileThenReindexGivesTheSameResults() throws IOException {
        store = open();
        store.createIndex("Score", false);
        for (int i = 0; i < 200; i++) {
            store.insert(json("{\"_id\":\"" + i + "\",\"Score\":" + (i % 37) + "}"));
        }
        Filter filter = Filter.parse("{\"Score\":{\"$gte\":30}}");
        List<ObjectNode> before = store.find(filter, 0).value();
        store.close();

        Files.delete(dir().resolve("Score.idx"));
        store = open(); // index absent : reconstruit automatiquement à l'ouverture
        assertThat(store.find(filter, 0).value()).isEqualTo(before);
        assertThat(store.find(filter, 0).stats().plan()).isEqualTo("IXSCAN");

        store.reindex();
        assertThat(store.find(filter, 0).value()).isEqualTo(before);
    }

    @Test
    void explainReportsIxscanWithAnIndexAndCollscanWithout() throws IOException {
        store = open();
        List<ObjectNode> docs = new ArrayList<>();
        for (int i = 0; i < 2_000; i++) {
            docs.add(json("{\"_id\":\"" + i + "\",\"OwnerUserId\":" + (i % 100) + ",\"Score\":" + i + ",\"pad\":\"" + "p".repeat(100) + "\"}"));
        }
        store.insertMany(docs);
        long fileSize = Files.size(store.dataFile());
        Filter byOwner = Filter.parse("{\"OwnerUserId\":41}");

        QueryStats without = store.find(byOwner, 0).stats();
        store.createIndex("OwnerUserId", false);
        QueryStats with = store.find(byOwner, 0).stats();

        assertThat(without.plan()).isEqualTo("COLLSCAN");
        assertThat(without.index()).isNull();
        assertThat(without.docsExamined()).isEqualTo(2_000);
        assertThat(without.bytesRead()).isEqualTo(fileSize);
        assertThat(with.plan()).isEqualTo("IXSCAN");
        assertThat(with.index()).isEqualTo("OwnerUserId");
        assertThat(with.returned()).isEqualTo(20);
        assertThat(with.keysExamined()).isEqualTo(20);
        assertThat(with.docsExamined()).isEqualTo(20);
        assertThat(with.bytesRead()).isLessThan(fileSize / 50);
        assertThat(with.considered()).anyMatch(c -> c.startsWith("IXSCAN OwnerUserId")).anyMatch(c -> c.startsWith("COLLSCAN"));

        // $gt strict : les documents de Score == 1990 ne sont même pas relus
        store.createIndex("Score", false);
        QueryStats range = store.find(Filter.parse("{\"Score\":{\"$gt\":1990}}"), 0).stats();
        assertThat(range.returned()).isEqualTo(9);
        assertThat(range.docsExamined()).isEqualTo(9);
    }

    @Test
    void plannerPicksTheMostSelectiveIndexAndAvoidsUselessOnes() {
        store = open();
        List<ObjectNode> docs = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            docs.add(json("{\"_id\":\"" + i + "\",\"OwnerUserId\":" + (i % 200) + ",\"PostTypeId\":" + (i % 2 + 1) + "}"));
        }
        store.insertMany(docs);
        store.createIndex("OwnerUserId", false);
        store.createIndex("PostTypeId", false);

        QueryStats both = store.find(Filter.parse("{\"PostTypeId\":1,\"OwnerUserId\":42}"), 0).stats();
        assertThat(both.index()).isEqualTo("OwnerUserId"); // 5 clés contre 500

        QueryStats useless = store.find(Filter.parse("{\"PostTypeId\":{\"$gte\":1}}"), 0).stats();
        assertThat(useless.plan()).isEqualTo("COLLSCAN"); // l'index renverrait tout : plus cher qu'un parcours

        Result<List<ObjectNode>> forced = store.find(Filter.parse("{\"PostTypeId\":{\"$gte\":1}}"), FindOptions.hint("PostTypeId", 0));
        assertThat(forced.stats().plan()).isEqualTo("IXSCAN");
        assertThat(forced.stats().bytesRead()).isGreaterThan(useless.bytesRead());
        assertThatThrownBy(() -> store.find(Filter.parse("{\"x\":1}"), FindOptions.hint("PostTypeId", 0)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void multikeyIndexOnArraysDoesNotIntersectBounds() {
        store = open();
        store.createIndex("Tags", false);
        store.insert(json("{\"_id\":\"a\",\"Tags\":[\"java\",\"nio\"]}"));
        store.insert(json("{\"_id\":\"b\",\"Tags\":[\"spring\"]}"));
        store.insert(json("{\"_id\":\"c\",\"n\":[5,25]}"));
        store.createIndex("n", false);

        Result<List<ObjectNode>> java = store.find(Filter.parse("{\"Tags\":\"java\"}"), 0);
        assertThat(ids(java)).containsExactly("a");
        assertThat(java.stats().plan()).isEqualTo("IXSCAN");
        assertThat(store.indexes()).filteredOn(i -> i.field().equals("Tags")).extracting(IndexInfo::multikey).containsExactly(true);
        // 25 > 10 et 5 < 20 : vrai sur deux éléments différents, donc le document correspond (comme MongoDB)
        assertThat(ids(store.find(Filter.parse("{\"n\":{\"$gt\":10,\"$lt\":20}}"), 0))).containsExactly("c");
    }

    @Test
    void idsSharingALongPrefixAreStillFoundExactly() {
        store = open();
        for (int i = 0; i < 50; i++) {
            store.insert(json("{\"_id\":\"53c2ae8528d75d572c06ad" + String.format("%02d", i) + "\",\"i\":" + i + "}"));
        }

        Result<java.util.Optional<ObjectNode>> found = store.findById("53c2ae8528d75d572c06ad17");

        assertThat(found.value().orElseThrow().get("i").asInt()).isEqualTo(17);
        assertThat(found.stats().keysExamined()).isEqualTo(50); // même préfixe de 15 octets : il faut relire
        assertThat(store.findById("53c2ae8528d75d572c06ad99").value()).isEmpty();
        assertThatThrownBy(() -> store.insert(json("{\"_id\":\"53c2ae8528d75d572c06ad17\"}"))).isInstanceOf(DuplicateIdException.class);
    }

    @Test
    void indexBehindTheDataIsCaughtUpFromDataJsonl() throws IOException {
        store = open();
        store.createIndex("OwnerUserId", false);
        for (int i = 0; i < 10; i++) {
            store.insert(json("{\"_id\":\"" + i + "\",\"OwnerUserId\":" + (i % 3) + "}"));
        }
        store.close();
        // crash simulé : la dernière ligne est dans data.jsonl mais aucun journal d'index ne l'a reçue
        for (String index : List.of("_id", "OwnerUserId")) {
            truncateBy(dir().resolve(index + ".idx.log"), 2 * 32);
        }

        store = open();

        assertThat(ids(store.find(Filter.parse("{\"OwnerUserId\":0}"), 0))).containsExactly("0", "3", "6", "9");
        assertThat(store.findById("9").value()).isPresent();
        assertThatThrownBy(() -> store.insert(json("{\"_id\":\"9\"}"))).isInstanceOf(DuplicateIdException.class);
    }

    @Test
    void tornOrInconsistentIndexFilesAreRepaired() throws IOException {
        store = open();
        store.createIndex("OwnerUserId", false);
        for (int i = 0; i < 10; i++) {
            store.insert(json("{\"_id\":\"" + i + "\",\"OwnerUserId\":" + (i % 3) + "}"));
        }
        store.close();
        // une seule des deux index a perdu la fin de son journal : ils sont décalés → reconstruction complète
        truncateBy(dir().resolve("OwnerUserId.idx.log"), 2 * 32);
        // fin de journal à moitié écrite
        Files.write(dir().resolve("_id.idx.log"), "garbage".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);

        store = open();
        assertThat(ids(store.find(Filter.parse("{\"OwnerUserId\":0}"), 0))).containsExactly("0", "3", "6", "9");
        store.close();

        // en-tête détruit
        try (FileChannel ch = FileChannel.open(dir().resolve("OwnerUserId.idx"), StandardOpenOption.WRITE)) {
            ch.write(java.nio.ByteBuffer.wrap("XXXXXXXX".getBytes(StandardCharsets.US_ASCII)), 0);
        }
        store = open();
        assertThat(ids(store.find(Filter.parse("{\"OwnerUserId\":0}"), 0))).containsExactly("0", "3", "6", "9");
    }

    @Test
    void indexPointingToACorruptLineFallsBackToCollscan() throws IOException {
        store = open();
        store.createIndex("Score", false);
        store.insert(json("{\"_id\":\"1\",\"Score\":10}"));
        store.insert(json("{\"_id\":\"2\",\"Score\":20}"));
        store.close();
        List<String> lines = Files.readAllLines(store.dataFile());
        lines.set(1, lines.get(1).replace("\"Score\":20", "\"Score\":29")); // CRC faux
        Files.write(store.dataFile(), lines);

        store = open();
        Result<List<ObjectNode>> result = store.find(Filter.parse("{\"Score\":{\"$gte\":0}}"), FindOptions.hint("Score", 0));

        assertThat(ids(result)).containsExactly("1");
        assertThat(result.stats().plan()).isEqualTo("COLLSCAN");
        store.reindex();
        assertThat(ids(store.find(Filter.parse("{\"Score\":{\"$gte\":0}}"), FindOptions.hint("Score", 0)))).containsExactly("1");
    }

    @Test
    void indexOnADottedPathAndDropIndex() {
        store = open();
        store.insert(json("{\"_id\":\"1\",\"owner\":{\"name\":\"bob\"}}"));
        store.insert(json("{\"_id\":\"2\",\"owner\":{\"name\":\"alice\"}}"));
        insertFillers(20);
        store.createIndex("owner.name", false);

        Result<List<ObjectNode>> bob = store.find(Filter.parse("{\"owner.name\":\"bob\"}"), 0);
        assertThat(ids(bob)).containsExactly("1");
        assertThat(bob.stats().index()).isEqualTo("owner.name");

        assertThat(store.createIndex("owner.name", false)).isFalse();
        assertThat(store.dropIndex("owner.name")).isTrue();
        assertThat(store.dropIndex("owner.name")).isFalse();
        assertThat(store.find(Filter.parse("{\"owner.name\":\"bob\"}"), 0).stats().plan()).isEqualTo("COLLSCAN");
        assertThat(Files.exists(dir().resolve("owner.name.idx"))).isFalse();
        assertThatThrownBy(() -> store.dropIndex("_id")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.createIndex("bad name", false)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void indexesSurviveManyMergesAndReopen() {
        options = options.withIndexLogThreshold(20);
        store = open();
        store.createIndex("Score", false);
        for (int i = 0; i < 300; i++) {
            store.insert(json("{\"_id\":\"" + i + "\",\"Score\":" + i + "}"));
        }
        for (int i = 0; i < 300; i += 3) {
            store.update(String.valueOf(i), json("{\"Score\":" + (-i) + "}"));
        }
        reopen();

        assertThat(store.find(Filter.parse("{\"Score\":{\"$lt\":0}}"), 0).value()).hasSize(99); // 0 n'est pas < 0
        assertThat(store.find(Filter.parse("{\"Score\":{\"$gte\":0}}"), 0).value()).hasSize(201);
        assertThat(store.indexes()).allSatisfy(i -> assertThat(i.logEntries()).isLessThan(20));
    }

    // ------------------------------------------------------------------ helpers

    private FileDocumentStore open() {
        return FileDocumentStore.open("test", dir(), options, MAPPER);
    }

    private void reopen() {
        store.close();
        store = open();
    }

    private Path dir() {
        return tmp.resolve("collections").resolve("test");
    }

    /** Des documents sans rapport, pour qu'un index sélectif soit moins cher qu'un parcours complet. */
    private void insertFillers(int count) {
        for (int i = 0; i < count; i++) {
            store.insert(json("{\"_id\":\"filler" + i + "\",\"OwnerUserId\":" + (1000 + i) + ",\"pad\":\"" + "f".repeat(50) + "\"}"));
        }
    }

    private static List<String> ids(Result<List<ObjectNode>> result) {
        return result.value().stream().map(d -> d.get("_id").asText()).toList();
    }

    private static void truncateBy(Path file, long bytes) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            ch.truncate(Math.max(0, ch.size() - bytes));
        }
    }
}
