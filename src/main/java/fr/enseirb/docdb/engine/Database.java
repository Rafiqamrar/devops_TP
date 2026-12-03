package fr.enseirb.docdb.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import fr.enseirb.docdb.engine.partition.PartitionStrategy;
import fr.enseirb.docdb.engine.partition.PartitionedCollection;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Point d'entrée du moteur : un répertoire de données qui contient des collections.
 * <pre>
 * DATA_DIR/
 *   collections/
 *     posts/data.jsonl            collection simple (un fichier)
 *     posts8/meta.json, p00/ …    collection partitionnée (un dossier par partition)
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
    private final Map<String, DocumentStore> collections = new ConcurrentHashMap<>();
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

    /** Ouvre une collection : partitionnée si son {@code meta.json} le dit, sinon un seul fichier (créé s'il manque). */
    public DocumentStore collection(String name) {
        if (closed) {
            throw new DocDbException("base fermée");
        }
        Path dir = collectionDir(name);
        return collections.computeIfAbsent(name, n -> PartitionedCollection.isPartitioned(dir)
                ? PartitionedCollection.open(n, dir, options, mapper)
                : FileDocumentStore.open(n, dir, options, mapper));
    }

    /** Les collections présentes sur le disque, par ordre alphabétique. */
    public List<String> collectionNames() {
        Path root = dataDir.resolve("collections");
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(root)) {
            return entries.filter(Files::isDirectory).map(p -> p.getFileName().toString())
                    .filter(n -> COLLECTION_NAME.matcher(n).matches()).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** {@code true} si la collection existe sur le disque (sans la créer). */
    public boolean exists(String name) {
        return Files.isDirectory(collectionDir(name));
    }

    /** Ferme et supprime une collection et tous ses fichiers. {@code false} si elle n'existe pas. */
    public boolean drop(String name) {
        Path dir = collectionDir(name);
        DocumentStore open = collections.remove(name);
        if (open != null) {
            open.close();
        }
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path f : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(f);
            }
        } catch (IOException e) {
            throw new DocDbException("suppression impossible de la collection " + name, e);
        }
        return true;
    }

    public StoreOptions options() {
        return options;
    }

    /** Crée une collection partitionnée vide. Refuse un nom déjà utilisé. */
    public PartitionedCollection createPartitioned(String name, PartitionStrategy strategy) {
        if (closed) {
            throw new DocDbException("base fermée");
        }
        if (collections.containsKey(name)) {
            throw new IllegalArgumentException("la collection " + name + " existe déjà");
        }
        PartitionedCollection created = PartitionedCollection.create(name, collectionDir(name), strategy, options, mapper);
        collections.put(name, created);
        return created;
    }

    @Override
    public void close() {
        closed = true;
        collections.values().forEach(DocumentStore::close);
        collections.clear();
    }
}
