package fr.enseirb.docdb.cli;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.bench.PostsXmlGenerator;
import fr.enseirb.docdb.bench.PostsXmlLoader;
import fr.enseirb.docdb.engine.CollectionStats;
import fr.enseirb.docdb.engine.CompactionReport;
import fr.enseirb.docdb.engine.Database;
import fr.enseirb.docdb.engine.DocDbException;
import fr.enseirb.docdb.engine.DocumentStore;
import fr.enseirb.docdb.engine.Filter;
import fr.enseirb.docdb.engine.FsyncMode;
import fr.enseirb.docdb.engine.Result;
import fr.enseirb.docdb.engine.StoreOptions;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Ligne de commande. Le répertoire de données vient de {@code DATA_DIR} (défaut {@code ./data}).
 * <p>
 * Sortie : le résultat en JSON sur stdout, puis une ligne de mesure, par exemple
 * {@code [COLLSCAN] returned=1 bytesRead=… docsExamined=… filesOpened=1 time=…ms}.
 * Codes de sortie : 0 = OK, 1 = erreur, 2 = mauvaise utilisation.
 */
public final class DocDbCli {

    public static final int OK = 0;
    public static final int ERROR = 1;
    public static final int USAGE = 2;

    private static final String USAGE_TEXT = """
            Usage : java -jar target/docdb.jar [--fsync always|batch] <commande> [arguments]

            Commandes :
              insert  <collection> '<json>'               insère un document (_id généré s'il est absent)
              get     <collection> <id>                   lit un document par _id
              find    <collection> '<filtre>' [--limit N] cherche les documents ({} = tous)
              update  <collection> <id> '<patch>'         fusionne des champs ($set)
              replace <collection> <id> '<json>'          remplace le document entier
              delete  <collection> <id>                   supprime un document (tombstone)
              load    <collection> <Posts.xml>            charge un dump Stack Exchange
              compact <collection>                        réécrit le fichier sans les lignes mortes
              stats   <collection>                        documents vivants, lignes, taille
              gen-posts <Posts.xml> [--rows N]            génère un Posts.xml synthétique (défaut 59000 lignes)
              serve                                       démarre le serveur Spring Boot

            Environnement : DATA_DIR (défaut ./data)
            Exemples :
              java -jar target/docdb.jar insert posts '{"_id":"1","Title":"Hello","Score":3}'
              java -jar target/docdb.jar find posts '{"Score":{"$gt":100}}' --limit 5
            """;

    private final Path dataDir;
    private final PrintStream out;
    private final PrintStream err;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ObjectWriter pretty = mapper.writerWithDefaultPrettyPrinter();

    public DocDbCli(Path dataDir, PrintStream out, PrintStream err) {
        this.dataDir = dataDir;
        this.out = out;
        this.err = err;
    }

    public static void main(String[] args) {
        int code = new DocDbCli(Database.dataDirFromEnvironment(), System.out, System.err).run(args);
        System.out.flush();
        System.exit(code);
    }

    /** Options extraites de la ligne de commande ; le reste est positionnel. */
    private record Args(List<String> positional, FsyncMode fsync, int limit, int rows, boolean help) {

        static Args parse(String[] raw) {
            List<String> positional = new ArrayList<>();
            FsyncMode fsync = FsyncMode.ALWAYS;
            int limit = 0;
            int rows = PostsXmlGenerator.DEFAULT_ROWS;
            boolean help = false;
            for (int i = 0; i < raw.length; i++) {
                String arg = raw[i];
                String name = arg.contains("=") ? arg.substring(0, arg.indexOf('=')) : arg;
                switch (name) {
                    case "-h", "--help" -> help = true;
                    case "--fsync", "--limit", "--rows" -> {
                        String value;
                        if (arg.contains("=")) {
                            value = arg.substring(arg.indexOf('=') + 1);
                        } else if (i + 1 < raw.length) {
                            value = raw[++i];
                        } else {
                            throw new UsageException("valeur manquante pour " + name);
                        }
                        switch (name) {
                            case "--fsync" -> fsync = FsyncMode.parse(value);
                            case "--limit" -> limit = parseInt(name, value);
                            default -> rows = parseInt(name, value);
                        }
                    }
                    default -> {
                        if (arg.startsWith("--")) {
                            throw new UsageException("option inconnue : " + arg);
                        }
                        positional.add(arg);
                    }
                }
            }
            return new Args(List.copyOf(positional), fsync, limit, rows, help);
        }

        private static int parseInt(String option, String value) {
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException e) {
                throw new UsageException(option + " attend un entier : " + value);
            }
        }

        String command() {
            return positional.get(0);
        }

        /** Argument positionnel {@code i} : 0 = commande, 1 = collection, etc. */
        String get(int i) {
            return positional.get(i);
        }

        /** Vérifie que la commande a exactement {@code count} arguments. */
        void expect(int count, String synopsis) {
            if (positional.size() != count + 1) {
                throw new UsageException("usage : " + synopsis);
            }
        }
    }

    private static final class UsageException extends IllegalArgumentException {
        UsageException(String message) {
            super(message);
        }
    }

    public int run(String[] rawArgs) {
        Args args;
        try {
            args = Args.parse(rawArgs);
        } catch (IllegalArgumentException e) {
            err.println("Erreur : " + e.getMessage());
            err.print(USAGE_TEXT);
            return USAGE;
        }
        if (args.help()) {
            out.print(USAGE_TEXT);
            return OK;
        }
        if (args.positional().isEmpty()) {
            err.print(USAGE_TEXT);
            return USAGE;
        }
        try {
            if (args.command().equals("gen-posts")) {
                return genPosts(args);
            }
            try (Database db = new Database(dataDir, StoreOptions.of(args.fsync()))) {
                return switch (args.command()) {
                    case "insert" -> insert(db, args);
                    case "get" -> get(db, args);
                    case "find" -> find(db, args);
                    case "update" -> update(db, args);
                    case "replace" -> replace(db, args);
                    case "delete" -> delete(db, args);
                    case "load" -> load(db, args);
                    case "compact" -> compact(db, args);
                    case "stats" -> stats(db, args);
                    default -> throw new UsageException("commande inconnue : " + args.command());
                };
            }
        } catch (UsageException e) {
            err.println("Erreur : " + e.getMessage());
            err.print(USAGE_TEXT);
            return USAGE;
        } catch (IllegalArgumentException | DocDbException | IOException | UncheckedIOException e) {
            err.println("Erreur : " + e.getMessage());
            return ERROR;
        }
    }

    // ------------------------------------------------------------------ commandes

    private int insert(Database db, Args args) {
        args.expect(2, "insert <collection> '<json>'");
        DocumentStore store = db.collection(args.get(1));
        ObjectNode doc = parseObject(args.get(2));
        long start = System.nanoTime();
        String id = store.insert(doc);
        printJson(mapper.createObjectNode().put("_id", id));
        printTiming("WRITE", start);
        return OK;
    }

    private int get(Database db, Args args) {
        args.expect(2, "get <collection> <id>");
        Result<Optional<ObjectNode>> result = db.collection(args.get(1)).findById(args.get(2));
        printJson(result.value().orElse(null));
        out.println(result.stats().format());
        return OK;
    }

    private int find(Database db, Args args) {
        if (args.positional().size() == 2) {
            args = new Args(List.of(args.get(0), args.get(1), "{}"), args.fsync(), args.limit(), args.rows(), false);
        }
        args.expect(2, "find <collection> '<filtre json>' [--limit N]");
        Filter filter = Filter.parse(args.get(2));
        Result<List<ObjectNode>> result = db.collection(args.get(1)).find(filter, args.limit());
        printJson(mapper.valueToTree(result.value()));
        out.println(result.stats().format());
        return OK;
    }

    private int update(Database db, Args args) {
        args.expect(3, "update <collection> <id> '<patch json>'");
        return write(db, args, "updated", (store, id) -> store.update(id, parseObject(args.get(3))));
    }

    private int replace(Database db, Args args) {
        args.expect(3, "replace <collection> <id> '<json>'");
        return write(db, args, "replaced", (store, id) -> store.replace(id, parseObject(args.get(3))));
    }

    private int delete(Database db, Args args) {
        args.expect(2, "delete <collection> <id>");
        return write(db, args, "deleted", DocumentStore::delete);
    }

    @FunctionalInterface
    private interface WriteOp {
        boolean apply(DocumentStore store, String id);
    }

    private int write(Database db, Args args, String label, WriteOp op) {
        DocumentStore store = db.collection(args.get(1));
        String id = args.get(2);
        long start = System.nanoTime();
        boolean done = op.apply(store, id);
        printJson(mapper.createObjectNode().put("_id", id).put(label, done));
        printTiming("WRITE", start);
        return OK;
    }

    private int load(Database db, Args args) throws IOException {
        args.expect(2, "load <collection> <chemin/Posts.xml>");
        DocumentStore store = db.collection(args.get(1));
        PostsXmlLoader.LoadReport report = PostsXmlLoader.load(store, Path.of(args.get(2)),
                StoreOptions.DEFAULT_BATCH_SIZE, out::println);
        printJson(mapper.valueToTree(report));
        out.printf(Locale.ROOT, "[LOAD] rows=%d time=%.3fms (%.0f docs/s)%n",
                report.rows(), report.micros() / 1000.0, report.docsPerSecond());
        return OK;
    }

    private int compact(Database db, Args args) {
        args.expect(1, "compact <collection>");
        CompactionReport report = db.collection(args.get(1)).compact();
        printJson(mapper.valueToTree(report));
        out.printf(Locale.ROOT, "[COMPACT] lines=%d->%d bytes=%d->%d time=%.3fms%n", report.linesBefore(),
                report.linesAfter(), report.bytesBefore(), report.bytesAfter(), report.micros() / 1000.0);
        return OK;
    }

    private int stats(Database db, Args args) {
        args.expect(1, "stats <collection>");
        long start = System.nanoTime();
        CollectionStats stats = db.collection(args.get(1)).stats();
        printJson(mapper.valueToTree(stats));
        printTiming("STATS", start);
        return OK;
    }

    private int genPosts(Args args) throws IOException {
        args.expect(1, "gen-posts <chemin/Posts.xml> [--rows N]");
        if (args.rows() <= 0) {
            throw new UsageException("--rows doit être > 0");
        }
        Path target = Path.of(args.get(1));
        long start = System.nanoTime();
        long bytes = PostsXmlGenerator.generate(target, args.rows(), PostsXmlGenerator.DEFAULT_SEED);
        out.printf(Locale.ROOT, "%s : %d lignes, %d octets%n", target, args.rows(), bytes);
        printTiming("GEN", start);
        return OK;
    }

    // ------------------------------------------------------------------ sortie

    private ObjectNode parseObject(String text) {
        JsonNode node;
        try {
            node = mapper.readTree(text);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("JSON invalide : " + e.getOriginalMessage());
        }
        if (!(node instanceof ObjectNode object)) {
            throw new IllegalArgumentException("un objet JSON est attendu : " + text);
        }
        return object;
    }

    private void printJson(JsonNode node) {
        try {
            out.println(pretty.writeValueAsString(node));
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void printTiming(String label, long startNanos) {
        out.printf(Locale.ROOT, "[%s] time=%.3fms%n", label, (System.nanoTime() - startNanos) / 1_000_000.0);
    }
}
