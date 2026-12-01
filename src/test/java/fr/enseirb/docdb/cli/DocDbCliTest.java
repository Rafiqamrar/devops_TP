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
        assertThat(get.lastLine()).matches(STATS_LINE).contains("returned=1", "docsExamined=2");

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
        assertThat(cli("get", "posts", "3").lastLine()).contains("returned=1", "docsExamined=5");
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
