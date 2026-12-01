package fr.enseirb.docdb.cli;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import fr.enseirb.docdb.bench.JsonLoader;
import fr.enseirb.docdb.bench.PostsXmlGenerator;
import fr.enseirb.docdb.bench.PostsXmlLoader;
import fr.enseirb.docdb.engine.CollectionStats;
import fr.enseirb.docdb.engine.CompactionReport;
import fr.enseirb.docdb.engine.Database;
import fr.enseirb.docdb.engine.DocDbException;
import fr.enseirb.docdb.engine.DocumentStore;
import fr.enseirb.docdb.engine.Filter;
import fr.enseirb.docdb.engine.FindOptions;
import fr.enseirb.docdb.engine.FsyncMode;
import fr.enseirb.docdb.engine.QueryStats;
import fr.enseirb.docdb.engine.Result;
import fr.enseirb.docdb.engine.StoreOptions;
import fr.enseirb.docdb.engine.WriteStats;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Ligne de commande. Le répertoire de données vient de {@code DATA_DIR} (défaut {@code ./data}).
 * <p>
 * Sortie : le résultat en JSON sur stdout, puis une ligne de mesure, par exemple
 * {@code [COLLSCAN] returned=1 bytesRead=… docsExamined=… filesOpened=1 time=…ms} ou
 * {@code [IXSCAN] index=OwnerUserId returned=… bytesRead=… docsExamined=… filesOpened=2 keysExamined=… time=…ms}.
 * Codes de sortie : 0 = OK, 1 = erreur, 2 = mauvaise utilisation.
 */
public final class DocDbCli {

    public static final int OK = 0;
    public static final int ERROR = 1;
    public static final int USAGE = 2;

    private static final String USAGE_TEXT = """
            Usage : java -jar target/docdb.jar [options] <commande> [arguments]

            Commandes :
              insert  <collection> '<json>'               insère un document (_id généré s'il est absent)
              get     <collection> <id>                   lit un document par _id (index primaire)
              find    <collection> '<filtre>'             cherche les documents ({} = tous)
              update  <collection> <id> '<patch>'         fusionne des champs ($set)
              replace <collection> <id> '<json>'          remplace le document entier
              delete  <collection> <id>                   supprime un document (tombstone)
              load    <collection> <fichier>              charge un Posts.xml, ou un .json (tableau ou JSON Lines)
              compact <collection>                        réécrit le fichier sans les lignes mortes (index reconstruits)
              stats   <collection>                        documents vivants, lignes, taille
              create-index <collection> <champ> [--unique]  crée l'index <champ>.idx
              drop-index   <collection> <champ>           supprime un index secondaire
              indexes      <collection>                   liste les index
              reindex      <collection>                   reconstruit tous les index depuis data.jsonl
              gen-posts <Posts.xml> [--rows N]            génère un Posts.xml synthétique (défaut 59000 lignes)
              serve                                       démarre le serveur Spring Boot

            Options :
              --limit N          nombre maximum de résultats (find)
              --collscan         force le parcours complet, sans index (get, find)
              --hint <champ>     force l'index de ce champ (get, find)
              --explain          affiche le plan d'exécution au lieu des documents (get, find)
              --quiet            n'affiche que la ligne de mesure (get, find)
              --unique           index unique (create-index)
              --fsync always|batch   durabilité des écritures (défaut always)

            Environnement : DATA_DIR (défaut ./data)
            Exemples :
              java -jar target/docdb.jar insert posts '{"_id":"1","Title":"Hello","Score":3}'
              java -jar target/docdb.jar create-index posts Score
              java -jar target/docdb.jar find posts '{"Score":{"$gt":100}}' --explain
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
    private record Args(List<String> positional, FsyncMode fsync, int limit, int rows, boolean help,
                        boolean unique, boolean collscan, String hint, boolean explain, boolean quiet) {

        static Args parse(String[] raw) {
            List<String> positional = new ArrayList<>();
            FsyncMode fsync = FsyncMode.ALWAYS;
            int limit = 0;
            int rows = PostsXmlGenerator.DEFAULT_ROWS;
            boolean help = false;
            boolean unique = false;
            boolean collscan = false;
            String hint = null;
            boolean explain = false;
            boolean quiet = false;
            for (int i = 0; i < raw.length; i++) {
                String arg = raw[i];
                String name = arg.contains("=") && arg.startsWith("--") ? arg.substring(0, arg.indexOf('=')) : arg;
                switch (name) {
                    case "-h", "--help" -> help = true;
                    case "--unique" -> unique = true;
                    case "--collscan" -> collscan = true;
                    case "--explain" -> explain = true;
                    case "--quiet" -> quiet = true;
                    case "--fsync", "--limit", "--rows", "--hint" -> {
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
                            case "--hint" -> hint = value;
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
            if (collscan && hint != null) {
                throw new UsageException("--collscan et --hint s'excluent");
            }
            return new Args(List.copyOf(positional), fsync, limit, rows, help, unique, collscan, hint, explain, quiet);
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

        FindOptions findOptions() {
            if (collscan) {
                return FindOptions.collscan(limit);
            }
            return hint != null ? FindOptions.hint(hint, limit) : FindOptions.limit(limit);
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
                    case "create-index" -> createIndex(db, args);
                    case "drop-index" -> dropIndex(db, args);
                    case "indexes" -> indexes(db, args);
                    case "reindex" -> reindex(db, args);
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
        args.expect(2, "get <collection> <id> [--collscan | --hint <champ>] [--explain]");
        DocumentStore store = db.collection(args.get(1));
        Optional<ObjectNode> doc;
        QueryStats stats;
        if (args.collscan() || args.hint() != null) {
            Result<List<ObjectNode>> r = store.find(Filter.eq("_id", TextNode.valueOf(args.get(2))), args.findOptions());
            doc = r.value().stream().findFirst();
            stats = r.stats();
        } else {
            Result<Optional<ObjectNode>> r = store.findById(args.get(2));
            doc = r.value();
            stats = r.stats();
        }
        printResult(args, doc.orElse(null), stats);
        return OK;
    }

    private int find(Database db, Args args) {
        String synopsis = "find <collection> '<filtre json>' [--limit N] [--collscan | --hint <champ>] [--explain]";
        if (args.positional().size() == 2) {
            List<String> withFilter = List.of(args.get(0), args.get(1), "{}");
            args = new Args(withFilter, args.fsync(), args.limit(), args.rows(), false, args.unique(), args.collscan(),
                    args.hint(), args.explain(), args.quiet());
        }
        args.expect(2, synopsis);
        Filter filter = Filter.parse(args.get(2));
        Result<List<ObjectNode>> result = db.collection(args.get(1)).find(filter, args.findOptions());
        printResult(args, mapper.valueToTree(result.value()), result.stats());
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
        args.expect(2, "load <collection> <Posts.xml | fichier.json>");
        DocumentStore store = db.collection(args.get(1));
        Path source = Path.of(args.get(2));
        String fileName = source.getFileName().toString().toLowerCase(Locale.ROOT);
        PostsXmlLoader.LoadReport report = fileName.endsWith(".json") || fileName.endsWith(".jsonl") || fileName.endsWith(".ndjson")
                ? JsonLoader.load(store, source, StoreOptions.DEFAULT_BATCH_SIZE, out::println)
                : PostsXmlLoader.load(store, source, StoreOptions.DEFAULT_BATCH_SIZE, out::println);
        store.checkpoint(); // fusionne les journaux d'index : les lectures suivantes partent de fichiers triés
        WriteStats written = store.writeStats();
        printJson(mapper.valueToTree(report));
        out.printf(Locale.ROOT, "[LOAD] rows=%d time=%.3fms (%.0f docs/s) dataBytes=%d indexBytes=%d%n",
                report.rows(), report.micros() / 1000.0, report.docsPerSecond(), written.dataBytes(), written.indexBytes());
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
        DocumentStore store = db.collection(args.get(1));
        CollectionStats stats = store.stats();
        ObjectNode node = mapper.valueToTree(stats);
        node.set("indexes", mapper.valueToTree(store.indexes()));
        printJson(node);
        printTiming("STATS", start);
        return OK;
    }

    private int createIndex(Database db, Args args) {
        args.expect(2, "create-index <collection> <champ> [--unique]");
        DocumentStore store = db.collection(args.get(1));
        String field = args.get(2);
        long start = System.nanoTime();
        boolean created = store.createIndex(field, args.unique());
        ObjectNode node = mapper.createObjectNode().put("field", field).put("unique", args.unique()).put("created", created);
        store.indexes().stream().filter(i -> i.field().equals(field)).findFirst()
                .ifPresent(i -> node.put("entries", i.fileEntries()).put("fileBytes", i.fileBytes()));
        printJson(node);
        printTiming("INDEX", start);
        return OK;
    }

    private int dropIndex(Database db, Args args) {
        args.expect(2, "drop-index <collection> <champ>");
        boolean dropped = db.collection(args.get(1)).dropIndex(args.get(2));
        printJson(mapper.createObjectNode().put("field", args.get(2)).put("dropped", dropped));
        return OK;
    }

    private int indexes(Database db, Args args) {
        args.expect(1, "indexes <collection>");
        printJson(mapper.valueToTree(db.collection(args.get(1)).indexes()));
        return OK;
    }

    private int reindex(Database db, Args args) {
        args.expect(1, "reindex <collection>");
        DocumentStore store = db.collection(args.get(1));
        long start = System.nanoTime();
        store.reindex();
        printJson(mapper.valueToTree(store.indexes()));
        printTiming("REINDEX", start);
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

    /** Le résultat (ou le plan avec {@code --explain}, ou rien avec {@code --quiet}), puis la ligne de mesure. */
    private void printResult(Args args, JsonNode result, QueryStats stats) {
        if (args.explain()) {
            printJson(explain(stats));
        } else if (!args.quiet()) {
            printJson(result);
        }
        out.println(stats.format());
    }

    /** Le plan d'exécution, façon {@code explain("executionStats")} de MongoDB. */
    private ObjectNode explain(QueryStats s) {
        ObjectNode node = mapper.createObjectNode();
        node.put("plan", s.plan());
        if (s.index() == null) {
            node.putNull("index");
        } else {
            node.put("index", s.index());
        }
        node.put("returned", s.returned());
        node.put("keysExamined", s.keysExamined());
        node.put("docsExamined", s.docsExamined());
        node.put("bytesRead", s.bytesRead());
        node.put("indexBytesRead", s.indexBytesRead());
        node.put("dataBytesRead", s.bytesRead() - s.indexBytesRead());
        node.put("filesOpened", s.filesOpened());
        node.put("ms", BigDecimal.valueOf(s.micros()).movePointLeft(3).setScale(3, RoundingMode.HALF_UP));
        ArrayNode considered = node.putArray("considered");
        s.considered().forEach(considered::add);
        return node;
    }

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
