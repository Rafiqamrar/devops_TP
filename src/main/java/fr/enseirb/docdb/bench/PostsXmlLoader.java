package fr.enseirb.docdb.bench;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.engine.DocumentStore;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Charge un {@code Posts.xml} de Stack Exchange en streaming (StAX), sans jamais garder tout le fichier en mémoire.
 * <p>
 * Pour chaque {@code <row .../>} :
 * <ul>
 *   <li>{@code Id} devient {@code _id} (chaîne) ;</li>
 *   <li>les attributs de {@link #NUMERIC_ATTRIBUTES} deviennent des nombres ;</li>
 *   <li>{@code Tags} ({@code <a><b>}, ou {@code |a|b|} dans les dumps récents) devient le tableau {@code ["a","b"]} ;</li>
 *   <li>les autres attributs, dont les dates ISO-8601, restent des chaînes.</li>
 * </ul>
 * Les documents sont insérés par lots avec {@code insertMany}.
 */
public final class PostsXmlLoader {

    public static final Set<String> NUMERIC_ATTRIBUTES = Set.of("PostTypeId", "Score", "OwnerUserId", "ViewCount",
            "AnswerCount", "CommentCount", "ParentId", "AcceptedAnswerId");

    private static final int PROGRESS_EVERY = 10_000;
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    /** Bilan d'un chargement. */
    public record LoadReport(long rows, long batches, long micros) {
        public double docsPerSecond() {
            return micros == 0 ? 0 : rows * 1_000_000.0 / micros;
        }
    }

    private PostsXmlLoader() {
    }

    public static LoadReport load(DocumentStore store, Path xml, int batchSize, Consumer<String> progress) throws IOException {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);                  // pas de DTD ni d'entités externes (XXE)
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);

        long start = System.nanoTime();
        long rows = 0;
        long batches = 0;
        List<ObjectNode> batch = new ArrayList<>(batchSize);
        try (InputStream in = new BufferedInputStream(Files.newInputStream(xml), 1 << 16)) {
            XMLStreamReader reader = factory.createXMLStreamReader(in);
            try {
                while (reader.hasNext()) {
                    if (reader.next() == XMLStreamConstants.START_ELEMENT && reader.getLocalName().equals("row")) {
                        batch.add(toDocument(reader));
                        if (batch.size() == batchSize) {
                            store.insertMany(batch);
                            rows += batch.size();
                            batches++;
                            batch.clear();
                            if (rows % PROGRESS_EVERY == 0) {
                                progress.accept(progressLine(rows, start));
                            }
                        }
                    }
                }
            } finally {
                reader.close();
            }
        } catch (XMLStreamException e) {
            throw new IOException("XML invalide dans " + xml + " : " + e.getMessage(), e);
        }
        if (!batch.isEmpty()) {
            store.insertMany(batch);
            rows += batch.size();
            batches++;
        }
        long micros = (System.nanoTime() - start) / 1_000;
        progress.accept(String.format(Locale.ROOT, "%d posts chargés en %.2f s", rows, micros / 1e6));
        return new LoadReport(rows, batches, micros);
    }

    static ObjectNode toDocument(XMLStreamReader row) {
        ObjectNode doc = NODES.objectNode();
        for (int i = 0; i < row.getAttributeCount(); i++) {
            String name = row.getAttributeLocalName(i);
            String value = row.getAttributeValue(i);
            if (name.equals("Id")) {
                doc.put("_id", value);
            } else if (name.equals("Tags")) {
                doc.set("Tags", parseTags(value));
            } else if (NUMERIC_ATTRIBUTES.contains(name)) {
                putNumber(doc, name, value);
            } else {
                doc.put(name, value);
            }
        }
        return doc;
    }

    /** {@code <java><nio>} ou {@code |java|nio|} → {@code ["java","nio"]}. */
    static ArrayNode parseTags(String raw) {
        ArrayNode tags = NODES.arrayNode();
        if (raw.startsWith("<")) {
            int pos = 0;
            while (pos < raw.length()) {
                int open = raw.indexOf('<', pos);
                int close = open < 0 ? -1 : raw.indexOf('>', open + 1);
                if (close < 0) {
                    break;
                }
                if (close > open + 1) {
                    tags.add(raw.substring(open + 1, close));
                }
                pos = close + 1;
            }
        } else {
            for (String tag : raw.split("\\|")) {
                if (!tag.isBlank()) {
                    tags.add(tag.trim());
                }
            }
        }
        return tags;
    }

    private static void putNumber(ObjectNode doc, String name, String value) {
        try {
            long n = Long.parseLong(value.trim());
            if (n >= Integer.MIN_VALUE && n <= Integer.MAX_VALUE) {
                doc.put(name, (int) n);
            } else {
                doc.put(name, n);
            }
        } catch (NumberFormatException e) {
            doc.put(name, value); // valeur inattendue : on la garde telle quelle plutôt que de la perdre
        }
    }

    private static String progressLine(long rows, long startNanos) {
        double seconds = (System.nanoTime() - startNanos) / 1e9;
        return String.format(Locale.ROOT, "  %,d posts chargés (%.1f s, %.0f docs/s)", rows, seconds, rows / seconds);
    }
}
