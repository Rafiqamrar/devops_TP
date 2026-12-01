package fr.enseirb.docdb.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import fr.enseirb.docdb.engine.DocumentStore;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Charge un fichier JSON : un tableau de documents ({@code [ {...}, {...} ]}, comme un export {@code mongoexport
 * --jsonArray}) ou un document par ligne (JSON Lines). Le fichier est lu en streaming.
 * <p>
 * Les valeurs MongoDB Extended JSON sont converties en JSON simple : {@code {"$oid":"53c2…"}} → {@code "53c2…"},
 * {@code {"$date":"2009-04-01T00:00:00.000-0700"}} → la chaîne ISO, {@code {"$numberLong":"12"}} → {@code 12}.
 */
public final class JsonLoader {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private JsonLoader() {
    }

    public static PostsXmlLoader.LoadReport load(DocumentStore store, Path file, int batchSize, Consumer<String> progress)
            throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        long start = System.nanoTime();
        long rows = 0;
        long batches = 0;
        List<ObjectNode> batch = new ArrayList<>(batchSize);
        try (MappingIterator<JsonNode> it = mapper.readerFor(JsonNode.class).readValues(file.toFile())) {
            while (it.hasNextValue()) {
                JsonNode node = fromExtendedJson(it.nextValue());
                if (!(node instanceof ObjectNode doc)) {
                    throw new IOException(file + " : le document n°" + (rows + batch.size() + 1) + " n'est pas un objet JSON");
                }
                batch.add(doc);
                if (batch.size() == batchSize) {
                    store.insertMany(batch);
                    rows += batch.size();
                    batches++;
                    batch.clear();
                }
            }
        }
        if (!batch.isEmpty()) {
            store.insertMany(batch);
            rows += batch.size();
            batches++;
        }
        long micros = (System.nanoTime() - start) / 1_000;
        progress.accept(String.format(Locale.ROOT, "%d documents chargés en %.2f s", rows, micros / 1e6));
        return new PostsXmlLoader.LoadReport(rows, batches, micros);
    }

    /** Remplace récursivement les valeurs Extended JSON ({@code $oid}, {@code $date}, {@code $numberLong}…). */
    static JsonNode fromExtendedJson(JsonNode node) {
        if (node.isArray()) {
            ArrayNode out = NODES.arrayNode();
            node.forEach(element -> out.add(fromExtendedJson(element)));
            return out;
        }
        if (!node.isObject()) {
            return node;
        }
        if (node.size() == 1) {
            Map.Entry<String, JsonNode> only = node.properties().iterator().next();
            JsonNode value = only.getValue();
            switch (only.getKey()) {
                case "$oid" -> {
                    return TextNode.valueOf(value.asText());
                }
                case "$date" -> {
                    if (value.isTextual()) {
                        return value;
                    }
                    long millis = value.has("$numberLong") ? Long.parseLong(value.get("$numberLong").asText()) : value.asLong();
                    return TextNode.valueOf(Instant.ofEpochMilli(millis).toString());
                }
                case "$numberLong", "$numberInt" -> {
                    return LongNode.valueOf(Long.parseLong(value.asText()));
                }
                case "$numberDouble" -> {
                    return DoubleNode.valueOf(Double.parseDouble(value.asText()));
                }
                case "$numberDecimal" -> {
                    return DecimalNode.valueOf(new BigDecimal(value.asText()));
                }
                default -> {
                    // un objet ordinaire d'un seul champ
                }
            }
        }
        ObjectNode out = NODES.objectNode();
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            out.set(field.getKey(), fromExtendedJson(field.getValue()));
        }
        return out;
    }
}
