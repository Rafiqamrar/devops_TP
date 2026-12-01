package fr.enseirb.docdb.bench;

import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.engine.FileDocumentStore;
import fr.enseirb.docdb.engine.Filter;
import fr.enseirb.docdb.engine.FsyncMode;
import fr.enseirb.docdb.engine.StoreOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class PostsXmlLoaderTest {

    @TempDir
    Path tmp;

    @Test
    void loadsTheSamplePostsWithTypedFields() throws Exception {
        List<String> progress = new ArrayList<>();
        try (FileDocumentStore store = FileDocumentStore.open(tmp.resolve("posts"), StoreOptions.of(FsyncMode.BATCH))) {

            PostsXmlLoader.LoadReport report = PostsXmlLoader.load(store, sample(), 2, progress::add);

            assertThat(report.rows()).isEqualTo(5);
            assertThat(report.batches()).isEqualTo(3); // lots de 2 : 2 + 2 + 1
            assertThat(progress).last().asString().contains("5 posts chargés");
            assertThat(store.stats().liveDocs()).isEqualTo(5);

            ObjectNode question = store.findById("1").value().orElseThrow();
            assertThat(question.get("_id").isTextual()).isTrue();
            assertThat(question.has("Id")).isFalse();
            assertThat(question.get("PostTypeId").isInt()).isTrue();
            assertThat(question.get("PostTypeId").asInt()).isEqualTo(1);
            assertThat(question.get("Score").asInt()).isEqualTo(152);
            assertThat(question.get("ViewCount").asInt()).isEqualTo(23456);
            assertThat(question.get("OwnerUserId").asInt()).isEqualTo(41);
            assertThat(question.get("AcceptedAnswerId").asInt()).isEqualTo(3);
            assertThat(question.get("AnswerCount").asInt()).isEqualTo(2);
            assertThat(question.get("CommentCount").asInt()).isEqualTo(3);
            assertThat(question.get("CreationDate").asText()).isEqualTo("2010-07-19T19:12:12.510");
            assertThat(question.get("Title").asText()).isEqualTo("Reading a large file with NIO");
            assertThat(question.get("Body").asText()).isEqualTo("<p>How should I read a large file &amp; index it?</p>\n");
            assertThat(question.get("Tags")).hasSize(3);
            assertThat(question.get("Tags").get(0).asText()).isEqualTo("java");
            assertThat(question.get("Tags").get(2).asText()).isEqualTo("file-io");

            ObjectNode answer = store.findById("2").value().orElseThrow();
            assertThat(answer.get("ParentId").asInt()).isEqualTo(1);
            assertThat(answer.has("Title")).isFalse();

            ObjectNode pipeTags = store.findById("4").value().orElseThrow();
            assertThat(pipeTags.get("Tags").toString()).isEqualTo("[\"java\",\"concurrency\"]");
            assertThat(pipeTags.has("OwnerUserId")).isFalse();

            assertThat(store.find(Filter.parse("{\"OwnerUserId\":41}"), 0).value())
                    .extracting(d -> d.get("_id").asText()).containsExactly("1", "3");
            assertThat(store.find(Filter.parse("{\"Score\":{\"$gt\":100}}"), 0).value())
                    .extracting(d -> d.get("_id").asText()).containsExactly("1", "5");
            assertThat(store.find(Filter.parse("{\"Tags\":\"java\"}"), 0).value()).hasSize(2);
        }
    }

    @Test
    void parsesBothTagFormats() {
        assertThat(PostsXmlLoader.parseTags("<java><nio>").toString()).isEqualTo("[\"java\",\"nio\"]");
        assertThat(PostsXmlLoader.parseTags("|java|nio|").toString()).isEqualTo("[\"java\",\"nio\"]");
        assertThat(PostsXmlLoader.parseTags("<c++><c#>").toString()).isEqualTo("[\"c++\",\"c#\"]");
        assertThat(PostsXmlLoader.parseTags("")).isEmpty();
    }

    @Test
    void generatorProducesAFileTheLoaderCanRead() throws Exception {
        Path xml = tmp.resolve("Posts.xml");
        long size = PostsXmlGenerator.generate(xml, 3_000, PostsXmlGenerator.DEFAULT_SEED);
        long again = PostsXmlGenerator.generate(tmp.resolve("Posts2.xml"), 3_000, PostsXmlGenerator.DEFAULT_SEED);
        assertThat(size).isEqualTo(again).isEqualTo(Files.size(xml));
        assertThat(Files.mismatch(xml, tmp.resolve("Posts2.xml"))).isEqualTo(-1); // déterministe

        try (FileDocumentStore store = FileDocumentStore.open(tmp.resolve("posts"), StoreOptions.of(FsyncMode.BATCH))) {
            PostsXmlLoader.LoadReport report = PostsXmlLoader.load(store, xml, 1000, line -> { });
            assertThat(report.rows()).isEqualTo(3_000);
            assertThat(report.batches()).isEqualTo(3);
            ObjectNode post = store.findById("42").value().orElseThrow();
            assertThat(post.get("PostTypeId").isInt()).isTrue();
            assertThat(post.get("Body").asText()).startsWith("<p>");
            assertThat(store.find(Filter.parse("{\"PostTypeId\":2,\"ParentId\":{\"$gte\":1}}"), 0).value()).isNotEmpty();
        }
    }

    private static Path sample() throws URISyntaxException {
        return Path.of(PostsXmlLoaderTest.class.getResource("/posts-sample.xml").toURI());
    }
}
