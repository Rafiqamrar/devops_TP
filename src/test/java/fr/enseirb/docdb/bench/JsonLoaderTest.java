package fr.enseirb.docdb.bench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.engine.FileDocumentStore;
import fr.enseirb.docdb.engine.Filter;
import fr.enseirb.docdb.engine.FsyncMode;
import fr.enseirb.docdb.engine.StoreOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class JsonLoaderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tmp;

    @Test
    void loadsAJsonArrayAndConvertsExtendedJson() throws Exception {
        Path sample = Path.of(getClass().getResource("/books-sample.json").toURI());
        List<String> progress = new ArrayList<>();
        try (FileDocumentStore store = FileDocumentStore.open(tmp.resolve("books"), StoreOptions.of(FsyncMode.BATCH))) {

            PostsXmlLoader.LoadReport report = JsonLoader.load(store, sample, 4, progress::add);

            assertThat(report.rows()).isEqualTo(6);
            assertThat(report.batches()).isEqualTo(2);
            assertThat(progress).last().asString().contains("6 documents chargés");
            ObjectNode first = store.findById("1").value().orElseThrow();
            assertThat(first.get("publishedDate").asText()).isEqualTo("2009-04-01T00:00:00.000-0700"); // {"$date": …}
            assertThat(first.get("pageCount").asInt()).isEqualTo(416);
            assertThat(first.get("authors")).hasSize(3);
            assertThat(store.findById("53c2ae8528d75d572c06ad9d").value()).isPresent(); // {"$oid": …}
            assertThat(store.find(Filter.parse("{\"categories\":\"PowerBuilder\"}"), 0).value()).hasSize(2);
        }
    }

    @Test
    void loadsJsonLines() throws Exception {
        Path file = tmp.resolve("docs.jsonl");
        Files.writeString(file, """
                {"_id":"a","n":{"$numberLong":"12"},"d":{"$date":{"$numberLong":"0"}}}
                {"_id":"b","n":3}
                """);
        try (FileDocumentStore store = FileDocumentStore.open(tmp.resolve("lines"), StoreOptions.of(FsyncMode.BATCH))) {

            JsonLoader.load(store, file, 1000, s -> { });

            ObjectNode a = store.findById("a").value().orElseThrow();
            assertThat(a.get("n").asLong()).isEqualTo(12);
            assertThat(a.get("d").asText()).isEqualTo("1970-01-01T00:00:00Z");
            assertThat(store.stats().liveDocs()).isEqualTo(2);
        }
    }

    @Test
    void ordinaryObjectsAreKept() throws Exception {
        assertThat(JsonLoader.fromExtendedJson(MAPPER.readTree("{\"owner\":{\"name\":\"bob\"},\"x\":[{\"$oid\":\"1\"}]}")))
                .isEqualTo(MAPPER.readTree("{\"owner\":{\"name\":\"bob\"},\"x\":[\"1\"]}"));
    }
}
