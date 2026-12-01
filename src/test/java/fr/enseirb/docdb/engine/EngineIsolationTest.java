package fr.enseirb.docdb.engine;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Le moteur ne dépend que du JDK et de Jackson : aucun import Spring dans {@code fr.enseirb.docdb.engine}. */
class EngineIsolationTest {

    @Test
    void engineHasNoSpringImport() throws IOException {
        Path engine = Path.of("src/main/java/fr/enseirb/docdb/engine");
        try (Stream<Path> files = Files.walk(engine)) {
            List<Path> sources = files.filter(p -> p.toString().endsWith(".java")).toList();
            assertThat(sources).isNotEmpty();
            for (Path source : sources) {
                assertThat(Files.readString(source)).as(source.toString())
                        .doesNotContain("import org.springframework")
                        .doesNotContain("fr.enseirb.docdb.cli")
                        .doesNotContain("fr.enseirb.docdb.bench");
            }
        }
    }
}
