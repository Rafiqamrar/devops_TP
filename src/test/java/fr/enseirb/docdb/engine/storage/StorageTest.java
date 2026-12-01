package fr.enseirb.docdb.engine.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.engine.FsyncMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StorageTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final RecordCodec codec = new RecordCodec(mapper);

    @TempDir
    Path tmp;

    @Test
    void codecRoundTripsAndKeepsOneRecordPerLine() throws Exception {
        ObjectNode doc = (ObjectNode) mapper.readTree("{\"_id\":\"1\",\"Body\":\"ligne 1\\nligne 2 é ✓\",\"n\":1.5}");
        byte[] line = codec.encode(LogRecord.put("1", 3, 42L, doc));

        String text = new String(line, StandardCharsets.UTF_8);
        assertThat(text).startsWith("{\"op\":\"put\",\"_id\":\"1\",\"_v\":3,\"_ts\":42,\"doc\":{")
                .matches("(?s).*,\"_crc\":\"[0-9a-f]{8}\"}\n");
        assertThat(text.indexOf('\n')).isEqualTo(text.length() - 1);
        assertThat(mapper.readTree(text).get("_crc").asText()).hasSize(8);

        LogRecord decoded = codec.decode(line, 0, line.length - 1);
        assertThat(decoded).isEqualTo(LogRecord.put("1", 3, 42L, doc));

        byte[] del = codec.encode(LogRecord.del("1", 4, 43L));
        assertThat(codec.decode(del, 0, del.length - 1)).isEqualTo(LogRecord.del("1", 4, 43L));
    }

    @Test
    void codecDetectsAnyFlippedByte() {
        byte[] line = codec.encode(LogRecord.del("abc", 2, 1L));
        for (int i = 0; i < line.length - 1; i++) {
            byte[] corrupted = line.clone();
            corrupted[i] ^= 0x01;
            assertThatThrownBy(() -> codec.decode(corrupted, 0, corrupted.length - 1))
                    .isInstanceOf(CorruptRecordException.class);
        }
    }

    @Test
    void appendReturnsTheOffsetOfEachLine() throws IOException {
        Path file = tmp.resolve("log.jsonl");
        try (AppendLog log = AppendLog.open(file, FsyncMode.ALWAYS, 1000)) {
            assertThat(log.append("aaa\n".getBytes())).isEqualTo(0);
            assertThat(log.append("bb\n".getBytes())).isEqualTo(4);
            assertThat(log.appendAll(List.of("c\n".getBytes(), "dddd\n".getBytes()))).containsExactly(7, 9);
            assertThat(log.size()).isEqualTo(14);
        }
        try (AppendLog log = AppendLog.open(file, FsyncMode.BATCH, 1000)) {
            assertThat(log.append("e\n".getBytes())).isEqualTo(14);
        }
        assertThat(Files.readString(file)).isEqualTo("aaa\nbb\nc\ndddd\ne\n");
    }

    @Test
    void repairTailTruncatesAfterTheLastNewline() throws IOException {
        Path file = tmp.resolve("log.jsonl");
        Files.writeString(file, "ok1\nok2\npartial-without-newline");
        AppendLog.repairTail(file);
        assertThat(Files.readString(file)).isEqualTo("ok1\nok2\n");

        Files.writeString(file, "x".repeat(20_000)); // aucune ligne complète, plus grand qu'un bloc de lecture
        AppendLog.repairTail(file);
        assertThat(Files.size(file)).isZero();
    }

    @Test
    void scannerSplitsLinesAcrossChunksWithExactOffsets() throws IOException {
        StringBuilder content = new StringBuilder();
        List<Long> expectedOffsets = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            expectedOffsets.add((long) content.length());
            content.append("line-").append(i).append("-").append("z".repeat(i * 7)).append('\n');
        }
        content.append("tail-without-newline");
        byte[] bytes = content.toString().getBytes(StandardCharsets.US_ASCII);

        List<Long> offsets = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        CountingInputStream in = new CountingInputStream(new ByteArrayInputStream(bytes));
        long consumed = LogScanner.scan(in, bytes.length, (offset, buf, off, len) -> {
            offsets.add(offset);
            lines.add(new String(buf, off, len, StandardCharsets.US_ASCII));
        });

        assertThat(offsets).isEqualTo(expectedOffsets);
        assertThat(lines).hasSize(300);
        assertThat(lines.get(299)).isEqualTo("line-299-" + "z".repeat(299 * 7));
        assertThat(in.count()).isEqualTo(bytes.length);
        assertThat(consumed).isEqualTo(bytes.length - "tail-without-newline".length());
    }
}
