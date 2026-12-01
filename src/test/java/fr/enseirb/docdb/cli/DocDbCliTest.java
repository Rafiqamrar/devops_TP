package fr.enseirb.docdb.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class DocDbCliTest {

    private static final String STATS_LINE =
            "\\[COLLSCAN] returned=\\d+ bytesRead=\\d+ docsExamined=\\d+ filesOpened=1 time=\\d+\\.\\d{3}ms";

    @TempDir
    Path dataDir;

    private final ObjectMapper mapper = new ObjectMapper();

    private record Run(int code, String out, String err) {
        String lastLine() {
            String[] lines = out.strip().split("\n");
            return lines[lines.length - 1];
        }

        String json() {
            return out.substring(0, out.lastIndexOf("\n[")).strip();
        }
    }

    private Run cli(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = new DocDbCli(dataDir, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run(args);
        return new Run(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void crudCommandsPrintJsonThenStats() throws Exception {
        Run insert = cli("insert", "posts", "{\"_id\":\"42\",\"Score\":120,\"OwnerUserId\":41}");
        assertThat(insert.code()).isZero();
        assertThat(mapper.readTree(insert.json()).get("_id").asText()).isEqualTo("42");
        assertThat(insert.lastLine()).matches("\\[WRITE] time=.*ms");
        assertThat(Files.exists(dataDir.resolve("collections/posts/data.jsonl"))).isTrue();

        cli("insert", "posts", "{\"_id\":\"43\",\"Score\":3,\"OwnerUserId\":41}");

        Run get = cli("get", "posts", "42");
        assertThat(get.code()).isZero();
        assertThat(mapper.readTree(get.json()).get("Score").asInt()).isEqualTo(120);
        assertThat(get.lastLine()).startsWith("[IXSCAN] index=_id returned=1").contains("docsExamined=1");
        assertThat(cli("get", "posts", "42", "--collscan").lastLine()).matches(STATS_LINE).contains("returned=1", "docsExamined=2");

        Run find = cli("find", "posts", "{\"OwnerUserId\":41}", "--limit", "1");
        JsonNode found = mapper.readTree(find.json());
        assertThat(found.isArray()).isTrue();
        assertThat(found).hasSize(1);
        assertThat(find.lastLine()).matches(STATS_LINE).contains("returned=1");

        assertThat(cli("find", "posts", "{\"Score\":{\"$gt\":100}}").lastLine()).contains("returned=1");
        assertThat(cli("find", "posts").lastLine()).contains("returned=2");

        Run update = cli("update", "posts", "42", "{\"Score\":121}");
        assertThat(mapper.readTree(update.json()).get("updated").asBoolean()).isTrue();
        assertThat(mapper.readTree(cli("get", "posts", "42").json()).get("_v").asInt()).isEqualTo(2);

        Run replace = cli("--fsync=batch", "replace", "posts", "42", "{\"Title\":\"new\"}");
        assertThat(mapper.readTree(replace.json()).get("replaced").asBoolean()).isTrue();

        Run delete = cli("delete", "posts", "43");
        assertThat(mapper.readTree(delete.json()).get("deleted").asBoolean()).isTrue();
        Run missing = cli("get", "posts", "43");
        assertThat(missing.json()).isEqualTo("null");
        assertThat(missing.lastLine()).contains("returned=0");

        Run stats = cli("stats", "posts");
        JsonNode s = mapper.readTree(stats.json());
        assertThat(s.get("liveDocs").asInt()).isEqualTo(1);
        assertThat(s.get("totalLines").asInt()).isEqualTo(5);

        Run compact = cli("compact", "posts");
        assertThat(mapper.readTree(compact.json()).get("linesAfter").asInt()).isEqualTo(1);
        assertThat(compact.lastLine()).startsWith("[COMPACT] lines=5->1");
    }

    @Test
    void loadCommandLoadsTheSample() throws Exception {
        Path sample = Path.of(getClass().getResource("/posts-sample.xml").toURI());

        Run load = cli("load", "posts", sample.toString());

        assertThat(load.code()).isZero();
        assertThat(load.out()).contains("5 posts chargés");
        assertThat(load.lastLine()).startsWith("[LOAD] rows=5");
        assertThat(cli("get", "posts", "3").lastLine()).contains("[IXSCAN]", "returned=1", "docsExamined=1");
        assertThat(cli("get", "posts", "3", "--collscan").lastLine()).contains("[COLLSCAN]", "returned=1", "docsExamined=5");
    }

    @Test
    void indexCommandsAndExplain() throws Exception {
        Path books = Path.of(getClass().getResource("/books-sample.json").toURI());
        assertThat(cli("load", "books", books.toString()).lastLine()).startsWith("[LOAD] rows=6");

        Run before = cli("find", "books", "{\"pageCount\":{\"$gt\":600}}", "--explain");
        assertThat(mapper.readTree(before.json()).get("plan").asText()).isEqualTo("COLLSCAN");

        Run create = cli("create-index", "books", "pageCount");
        assertThat(create.code()).isZero();
        assertThat(mapper.readTree(create.json()).get("entries").asInt()).isEqualTo(6);
        assertThat(Files.exists(dataDir.resolve("collections/books/pageCount.idx"))).isTrue();

        Run explain = cli("find", "books", "{\"pageCount\":{\"$gt\":600}}", "--explain");
        JsonNode plan = mapper.readTree(explain.json());
        assertThat(plan.get("plan").asText()).isEqualTo("IXSCAN");
        assertThat(plan.get("index").asText()).isEqualTo("pageCount");
        assertThat(plan.get("returned").asInt()).isEqualTo(1);
        assertThat(plan.get("docsExamined").asInt()).isEqualTo(1);
        assertThat(plan.get("considered")).hasSize(2);
        assertThat(explain.lastLine()).startsWith("[IXSCAN] index=pageCount returned=1");

        Run quiet = cli("find", "books", "{\"pageCount\":{\"$gt\":600}}", "--quiet");
        assertThat(quiet.out().strip().split("\n")).hasSize(1);
        assertThat(cli("find", "books", "{\"pageCount\":{\"$gt\":600}}", "--collscan").lastLine()).startsWith("[COLLSCAN]");
        assertThat(cli("find", "books", "{\"pageCount\":{\"$gte\":0}}", "--hint", "pageCount").lastLine()).startsWith("[IXSCAN]");

        Run unique = cli("create-index", "books", "isbn", "--unique");
        assertThat(unique.code()).isEqualTo(DocDbCli.ERROR);
        assertThat(unique.err()).contains("index unique isbn", "1884777686", "18 et 20");

        JsonNode list = mapper.readTree(cli("indexes", "books").out()); // JSON seul, sans ligne de mesure
        assertThat(list).extracting(n -> n.get("field").asText()).containsExactly("_id", "pageCount");
        assertThat(cli("reindex", "books").lastLine()).startsWith("[REINDEX]");
        assertThat(mapper.readTree(cli("drop-index", "books", "pageCount").out()).get("dropped").asBoolean()).isTrue();
        assertThat(cli("find", "books", "{}", "--collscan", "--hint", "x").code()).isEqualTo(DocDbCli.USAGE);
    }

    @Test
    void partitionedCollectionCommands() throws Exception {
        Path sample = Path.of(getClass().getResource("/posts-sample.xml").toURI());

        Run create = cli("create-collection", "posts4", "--partition-key", "OwnerUserId", "--partitions", "4");
        assertThat(create.code()).isZero();
        assertThat(mapper.readTree(create.out()).get("partitions")).hasSize(5); // p00…p03 + p_null
        assertThat(cli("create-collection", "posts4", "--partition-key", "OwnerUserId").code()).isEqualTo(DocDbCli.ERROR);
        assertThat(cli("load", "posts4", sample.toString()).lastLine()).startsWith("[LOAD] rows=5");

        Run onKey = cli("find", "posts4", "{\"OwnerUserId\":41}", "--explain");
        JsonNode plan = mapper.readTree(onKey.json());
        assertThat(plan.get("returned").asInt()).isEqualTo(2);
        assertThat(plan.get("partitionsRead").asInt()).isEqualTo(1);
        assertThat(onKey.lastLine()).contains("partitions=1/");
        assertThat(cli("find", "posts4", "{}", "--quiet").lastLine()).contains("returned=5");
        assertThat(cli("get", "posts4", "3").lastLine()).startsWith("[IXSCAN] index=_id partitions=1/").contains("returned=1");

        JsonNode partitions = mapper.readTree(cli("partitions", "posts4").out());
        assertThat(partitions.get("strategy").asText()).isEqualTo("hash(OwnerUserId) mod 4");
        assertThat(partitions.get("partitions")).extracting(p -> p.get("liveDocs").asLong()).contains(1L);
        assertThat(cli("find", "posts4", "{\"OwnerUserId\":41}", "--quiet", "--repeat", "3").out()).contains("[REPEAT] runs=3");

        Run years = cli("create-collection", "years", "--partition-key", "CreationDate", "--strategy", "range", "--bounds", "2011,2012");
        assertThat(mapper.readTree(years.out()).get("partitions")).extracting(JsonNode::asText)
                .containsExactly("p_min", "p_2011", "p_2012", "p_null");
        assertThat(cli("create-collection", "bad", "--partition-key", "x", "--strategy", "range").code()).isEqualTo(DocDbCli.USAGE);
        assertThat(cli("partitions", "plain").code()).isEqualTo(DocDbCli.ERROR);
    }

    @Test
    void genPostsWritesAnXmlFile() {
        Path xml = dataDir.resolve("gen/Posts.xml");

        Run gen = cli("gen-posts", xml.toString(), "--rows", "50");

        assertThat(gen.code()).isZero();
        assertThat(xml).exists();
        assertThat(cli("load", "posts", xml.toString()).lastLine()).startsWith("[LOAD] rows=50");
    }

    @Test
    void errorsAndUsage() {
        cli("insert", "posts", "{\"_id\":\"1\"}");

        Run duplicate = cli("insert", "posts", "{\"_id\":\"1\"}");
        assertThat(duplicate.code()).isEqualTo(DocDbCli.ERROR);
        assertThat(duplicate.err()).contains("_id déjà présent : 1");

        assertThat(cli("find", "posts", "{\"a\":{\"$regex\":\"x\"}}").code()).isEqualTo(DocDbCli.ERROR);
        assertThat(cli("insert", "posts", "not json").code()).isEqualTo(DocDbCli.ERROR);
        assertThat(cli("get", "../etc", "1").code()).isEqualTo(DocDbCli.ERROR);
        assertThat(cli("frobnicate", "posts").code()).isEqualTo(DocDbCli.USAGE);
        assertThat(cli("get", "posts").code()).isEqualTo(DocDbCli.USAGE);
        assertThat(cli("--fsync", "sometimes", "get", "posts", "1").code()).isEqualTo(DocDbCli.USAGE);
        assertThat(cli().code()).isEqualTo(DocDbCli.USAGE);
        assertThat(cli("--help").out()).contains("Usage");
    }
}
