package fr.enseirb.docdb.bench;

import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamWriter;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * Génère un {@code Posts.xml} synthétique au format des dumps Stack Exchange, pour faire tourner le bench sans le
 * vrai dump. Avec la même graine, on obtient toujours le même fichier, donc des mesures reproductibles.
 * <p>
 * Le fichier ressemble au vrai : environ 40 % de questions et 60 % de réponses (avec {@code ParentId}), des scores
 * à longue traîne (environ 0,2 % au-dessus de 100), quelques utilisateurs très actifs ({@code OwnerUserId} plus
 * fréquent pour les petits ids, 2 % de posts sans propriétaire), des {@code Body} HTML d'environ 1 Ko et des tags
 * {@code <a><b>}.
 */
public final class PostsXmlGenerator {

    public static final int DEFAULT_ROWS = 59_000;
    public static final long DEFAULT_SEED = 42;

    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS");
    private static final String[] TAGS = {"java", "python", "javascript", "c++", "c#", "sql", "linux", "docker",
            "kubernetes", "git", "bash", "spring", "spring-boot", "maven", "json", "xml", "regex", "performance",
            "multithreading", "concurrency", "nio", "file-io", "database", "nosql", "mongodb", "indexing", "algorithm",
            "data-structures", "networking", "http", "rest", "security", "testing", "junit", "jackson", "streams",
            "lambda", "generics", "memory", "garbage-collection"};
    private static final String[] WORDS = {"the", "a", "file", "data", "index", "query", "read", "write", "thread",
            "lock", "buffer", "stream", "channel", "disk", "memory", "record", "document", "value", "key", "page",
            "error", "exception", "method", "class", "object", "array", "list", "map", "string", "number", "when",
            "why", "how", "is", "are", "not", "with", "without", "from", "into", "after", "before", "slow", "fast",
            "large", "small", "each", "every", "my", "your", "this", "that", "should", "could", "would", "returns",
            "throws", "fails", "works", "compiles", "loop", "call", "server", "client", "request", "response", "cache"};
    private static final String[] VERBS = {"read", "parse", "index", "sort", "lock", "stream", "compress", "cache",
            "serialize", "split", "merge", "flush", "validate"};

    private PostsXmlGenerator() {
    }

    /** Écrit {@code rows} posts dans {@code target} et renvoie la taille du fichier. */
    public static long generate(Path target, int rows, long seed) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Random rnd = new Random(seed);
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(target), 1 << 16)) {
            XMLStreamWriter xml = XMLOutputFactory.newFactory().createXMLStreamWriter(out, "UTF-8");
            xml.writeStartDocument("utf-8", "1.0");
            xml.writeCharacters("\n");
            xml.writeStartElement("posts");
            xml.writeCharacters("\n");
            List<Integer> questions = new ArrayList<>();
            LocalDateTime date = LocalDateTime.of(2010, 7, 19, 19, 12, 12, 510_000_000);
            for (int id = 1; id <= rows; id++) {
                date = date.plusSeconds(1 + rnd.nextInt(3_600)).plusNanos(rnd.nextInt(1_000) * 1_000_000L);
                boolean question = questions.isEmpty() || rnd.nextDouble() < 0.4;
                writeRow(xml, rnd, id, rows, question, questions, date);
                if (question) {
                    questions.add(id);
                }
            }
            xml.writeEndElement();
            xml.writeCharacters("\n");
            xml.writeEndDocument();
            xml.close();
        } catch (XMLStreamException e) {
            throw new IOException("génération impossible : " + e.getMessage(), e);
        }
        return Files.size(target);
    }

    private static void writeRow(XMLStreamWriter xml, Random rnd, int id, int rows, boolean question,
                                 List<Integer> questions, LocalDateTime date) throws XMLStreamException {
        xml.writeCharacters("  ");
        xml.writeEmptyElement("row");
        xml.writeAttribute("Id", Integer.toString(id));
        xml.writeAttribute("PostTypeId", question ? "1" : "2");
        if (question && rnd.nextDouble() < 0.35 && id + 1 <= rows) {
            xml.writeAttribute("AcceptedAnswerId", Integer.toString(id + 1 + rnd.nextInt(Math.min(40, rows - id))));
        }
        if (!question) {
            // une réponse porte plutôt sur une question récente
            int back = Math.min(questions.size() - 1, (int) Math.abs(rnd.nextGaussian() * 300));
            xml.writeAttribute("ParentId", Integer.toString(questions.get(questions.size() - 1 - back)));
        }
        xml.writeAttribute("CreationDate", ISO.format(date));
        xml.writeAttribute("Score", Integer.toString(score(rnd)));
        if (question) {
            xml.writeAttribute("ViewCount", Integer.toString(20 + (int) Math.min(500_000, pareto(rnd, 1.1) * 150)));
        }
        xml.writeAttribute("Body", body(rnd));
        if (rnd.nextDouble() < 0.98) {
            // loi de puissance : les petits ids postent beaucoup (l'utilisateur 41 a une quarantaine de posts)
            xml.writeAttribute("OwnerUserId", Integer.toString(1 + (int) (Math.pow(rnd.nextDouble(), 2.5) * 30_000)));
        }
        if (rnd.nextDouble() < 0.3) {
            xml.writeAttribute("LastEditorUserId", Integer.toString(1 + rnd.nextInt(30_000)));
            xml.writeAttribute("LastEditDate", ISO.format(date.plusHours(1 + rnd.nextInt(2_000))));
        }
        xml.writeAttribute("LastActivityDate", ISO.format(date.plusHours(rnd.nextInt(5_000))));
        if (question) {
            xml.writeAttribute("Title", title(rnd));
            xml.writeAttribute("Tags", tags(rnd));
            xml.writeAttribute("AnswerCount", Integer.toString(rnd.nextInt(9)));
        }
        xml.writeAttribute("CommentCount", Integer.toString((int) Math.min(30, pareto(rnd, 1.5) - 1)));
        xml.writeAttribute("ContentLicense", "CC BY-SA 3.0");
        xml.writeCharacters("\n");
    }

    /** Longue traîne : P(score > 100) ≈ 0,2 %. 8 % de scores négatifs. */
    private static int score(Random rnd) {
        if (rnd.nextDouble() < 0.08) {
            return -(1 + rnd.nextInt(5));
        }
        return (int) Math.min(20_000, pareto(rnd, 1.3)) - 1;
    }

    /** Loi de Pareto (xm = 1). */
    private static double pareto(Random rnd, double alpha) {
        return Math.pow(1 - rnd.nextDouble(), -1 / alpha);
    }

    private static String title(Random rnd) {
        return "How to " + pick(rnd, VERBS) + " a " + pick(rnd, WORDS) + " " + pick(rnd, WORDS) + " with "
                + pick(rnd, TAGS) + "?";
    }

    private static String tags(Random rnd) {
        Set<String> chosen = new LinkedHashSet<>();
        int count = 1 + rnd.nextInt(4);
        while (chosen.size() < count) {
            chosen.add(pick(rnd, TAGS));
        }
        StringBuilder sb = new StringBuilder();
        chosen.forEach(tag -> sb.append('<').append(tag).append('>'));
        return sb.toString();
    }

    private static String body(Random rnd) {
        StringBuilder sb = new StringBuilder();
        int paragraphs = 1 + rnd.nextInt(4);
        for (int p = 0; p < paragraphs; p++) {
            sb.append("<p>");
            int words = 10 + rnd.nextInt(70);
            for (int w = 0; w < words; w++) {
                if (w > 0) {
                    sb.append(' ');
                }
                sb.append(pick(rnd, WORDS));
            }
            // pas de \n : dans un attribut XML, le parseur le remplacerait par un espace
            sb.append(".</p>");
            if (rnd.nextDouble() < 0.2) {
                sb.append("<pre><code>for (int i = 0; i &lt; n; i++) { ").append(pick(rnd, VERBS))
                        .append("(").append(pick(rnd, WORDS)).append("[i]); }</code></pre>");
            }
        }
        return sb.toString();
    }

    private static String pick(Random rnd, String[] values) {
        return values[rnd.nextInt(values.length)];
    }
}
