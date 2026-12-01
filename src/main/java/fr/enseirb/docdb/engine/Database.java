package fr.enseirb.docdb.engine;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Point d'entrée du moteur : un répertoire de données qui contient des collections.
 * <pre>
 * DATA_DIR/
 *   collections/
 *     posts/data.jsonl
 * </pre>
 * Les collections sont ouvertes à la demande, puis gardées ouvertes jusqu'à {@link #close()}.
 */
public final class Database implements AutoCloseable {

    public static final String DATA_DIR_ENV = "DATA_DIR";
    public static final Path DEFAULT_DATA_DIR = Path.of("data");

    private static final Pattern COLLECTION_NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final Path dataDir;
    private final StoreOptions options;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, FileDocumentStore> collections = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public Database(Path dataDir, StoreOptions options) {
        this.dataDir = dataDir;
        this.options = options;
    }

    /** Valeur de la variable d'environnement {@code DATA_DIR}, ou {@code ./data} si elle n'est pas définie. */
    public static Path dataDirFromEnvironment() {
        String value = System.getenv(DATA_DIR_ENV);
        return value == null || value.isBlank() ? DEFAULT_DATA_DIR : Path.of(value);
    }

    public Path dataDir() {
        return dataDir;
    }

    public ObjectMapper mapper() {
        return mapper;
    }

    public Path collectionDir(String name) {
        if (!COLLECTION_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("nom de collection invalide : '" + name + "' (attendu : [A-Za-z0-9_-]{1,64})");
        }
        return dataDir.resolve("collections").resolve(name);
    }

    public DocumentStore collection(String name) {
        if (closed) {
            throw new DocDbException("base fermée");
        }
        Path dir = collectionDir(name);
        return collections.computeIfAbsent(name, n -> FileDocumentStore.open(n, dir, options, mapper));
    }

    @Override
    public void close() {
        closed = true;
        collections.values().forEach(FileDocumentStore::close);
        collections.clear();
    }
}
