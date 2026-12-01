package fr.enseirb.docdb.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.engine.storage.AppendLog;
import fr.enseirb.docdb.engine.storage.CorruptRecordException;
import fr.enseirb.docdb.engine.storage.CountingInputStream;
import fr.enseirb.docdb.engine.storage.LogRecord;
import fr.enseirb.docdb.engine.storage.LogScanner;
import fr.enseirb.docdb.engine.storage.RecordCodec;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Une collection stockée dans un seul fichier JSON Lines en ajout seul ({@code data.jsonl}).
 *
 * <h2>Écritures</h2>
 * Toute modification ajoute une ligne à la fin du fichier : {@code put} (nouvelle version complète du document)
 * ou {@code del} (tombstone). La version courante d'un {@code _id} est sa dernière ligne. {@code _v} augmente de 1
 * à chaque écriture du même {@code _id}, y compris quand on réinsère un id supprimé.
 * <p>
 * Pour refuser un doublon et calculer {@code _v} sans relire le fichier à chaque insertion, les écritures
 * s'appuient sur une table en mémoire {@code _id → (dernière _v, vivant ?)}. Elle est construite par un parcours
 * complet à la première écriture. <b>Les lectures ne s'en servent jamais</b> : elles restent en COLLSCAN.
 *
 * <h2>Lectures</h2>
 * {@code findById} et {@code find} parcourent tout le fichier, gardent la dernière version de chaque
 * {@code _id}, puis appliquent le filtre. Chaque lecture renvoie un {@link QueryStats}.
 *
 * <h2>Concurrence</h2>
 * Un {@link ReentrantReadWriteLock} par collection : lectures en parallèle, une seule écriture à la fois.
 */
public final class FileDocumentStore implements DocumentStore {

    public static final String DATA_FILE = "data.jsonl";
    public static final String COMPACT_TMP_FILE = "data.jsonl.compact.tmp";
    public static final String ID = "_id";
    public static final String VERSION = "_v";

    private static final System.Logger LOG = System.getLogger(FileDocumentStore.class.getName());

    private final String name;
    private final Path dir;
    private final Path file;
    private final StoreOptions options;
    private final ObjectMapper mapper;
    private final RecordCodec codec;
    private final AppendLog log;
    private final Lock readLock;
    private final Lock writeLock;

    /** {@code _id → dernière version}. Construite à la première écriture, protégée par le verrou d'écriture. */
    private Map<String, Version> versions;
    private boolean closed;

    private record Version(long v, boolean alive) {
    }

    /** La dernière ligne d'un {@code _id}, vue par la passe 1 de la compaction. */
    private record LastLine(long offset, long version, boolean alive) {
    }

    @FunctionalInterface
    private interface RecordVisitor {
        void visit(long offset, LogRecord record);
    }

    private record ScanResult(long bytesRead, long lines, long corruptLines, int filesOpened) {
        QueryStats toStats(long returned, long startNanos) {
            long micros = (System.nanoTime() - startNanos) / 1_000;
            return new QueryStats(QueryStats.COLLSCAN, returned, bytesRead, lines, filesOpened, micros);
        }
    }

    private FileDocumentStore(String name, Path dir, StoreOptions options, ObjectMapper mapper, AppendLog log) {
        this.name = name;
        this.dir = dir;
        this.file = log.path();
        this.options = options;
        this.mapper = mapper;
        this.codec = new RecordCodec(mapper);
        this.log = log;
        ReentrantReadWriteLock rw = new ReentrantReadWriteLock();
        this.readLock = rw.readLock();
        this.writeLock = rw.writeLock();
    }

    /**
     * Ouvre (ou crée) la collection stockée dans {@code dir}. Supprime le fichier temporaire d'une compaction
     * interrompue et retire une dernière ligne tronquée.
     */
    public static FileDocumentStore open(String name, Path dir, StoreOptions options, ObjectMapper mapper) {
        try {
            Files.createDirectories(dir);
            if (Files.deleteIfExists(dir.resolve(COMPACT_TMP_FILE))) {
                LOG.log(System.Logger.Level.WARNING, () -> dir + " : compaction interrompue, fichier temporaire supprimé");
            }
            AppendLog log = AppendLog.open(dir.resolve(DATA_FILE), options.fsync(), options.batchSize());
            return new FileDocumentStore(name, dir, options, mapper, log);
        } catch (IOException e) {
            throw new DocDbException("impossible d'ouvrir la collection " + name + " (" + dir + ")", e);
        }
    }

    public static FileDocumentStore open(Path dir, StoreOptions options) {
        return open(dir.getFileName().toString(), dir, options, new ObjectMapper());
    }

    public String name() {
        return name;
    }

    public Path dataFile() {
        return file;
    }

    // ================================================================== écritures

    @Override
    public String insert(ObjectNode doc) {
        ObjectNode prepared = prepareNew(doc);
        String id = prepared.get(ID).textValue();
        writeLock.lock();
        try {
            ensureOpen();
            Map<String, Version> table = versions();
            Version current = table.get(id);
            if (current != null && current.alive()) {
                throw new DuplicateIdException(id);
            }
            long v = nextVersion(current);
            append(LogRecord.put(id, v, now(), prepared));
            table.put(id, new Version(v, true));
            return id;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public List<String> insertMany(List<ObjectNode> docs) {
        List<ObjectNode> prepared = new ArrayList<>(docs.size());
        List<String> ids = new ArrayList<>(docs.size());
        Set<String> seen = new HashSet<>();
        for (ObjectNode doc : docs) {
            ObjectNode p = prepareNew(doc);
            String id = p.get(ID).textValue();
            if (!seen.add(id)) {
                throw new DuplicateIdException(id);
            }
            prepared.add(p);
            ids.add(id);
        }

        writeLock.lock();
        try {
            ensureOpen();
            Map<String, Version> table = versions();
            long[] newVersions = new long[ids.size()];
            for (int i = 0; i < ids.size(); i++) {
                Version current = table.get(ids.get(i));
                if (current != null && current.alive()) {
                    throw new DuplicateIdException(ids.get(i));
                }
                newVersions[i] = nextVersion(current);
            }
            long ts = now();
            int batch = options.batchSize();
            for (int from = 0; from < ids.size(); from += batch) {
                int to = Math.min(ids.size(), from + batch);
                List<byte[]> lines = new ArrayList<>(to - from);
                for (int i = from; i < to; i++) {
                    lines.add(codec.encode(LogRecord.put(ids.get(i), newVersions[i], ts, prepared.get(i))));
                }
                appendAll(lines);
                for (int i = from; i < to; i++) {
                    table.put(ids.get(i), new Version(newVersions[i], true));
                }
            }
            return ids;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public boolean update(String id, ObjectNode patch) {
        ObjectNode changes = normalizePatch(id, patch);
        writeLock.lock();
        try {
            ensureOpen();
            Version current = versions().get(id);
            if (current == null || !current.alive()) {
                return false;
            }
            LogRecord latest = latestRecord(id); // pas d'index : on relit le fichier pour avoir le document courant
            if (latest == null || !latest.isPut()) {
                throw new DocDbException("état incohérent : " + id + " vivant dans la table des versions mais pas dans le fichier");
            }
            ObjectNode merged = latest.doc();
            for (Map.Entry<String, JsonNode> change : changes.properties()) {
                setPath(merged, change.getKey(), change.getValue());
            }
            long v = current.v() + 1;
            append(LogRecord.put(id, v, now(), merged));
            versions.put(id, new Version(v, true));
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public boolean replace(String id, ObjectNode doc) {
        if (doc == null) {
            throw new IllegalArgumentException("document obligatoire");
        }
        JsonNode givenId = doc.get(ID);
        if (givenId != null && !givenId.isNull() && !idOf(givenId).equals(id)) {
            throw new IllegalArgumentException("_id ne peut pas être modifié (" + id + " → " + givenId.asText() + ")");
        }
        ObjectNode prepared = withId(id, doc);
        writeLock.lock();
        try {
            ensureOpen();
            Version current = versions().get(id);
            if (current == null || !current.alive()) {
                return false;
            }
            long v = current.v() + 1;
            append(LogRecord.put(id, v, now(), prepared));
            versions.put(id, new Version(v, true));
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public boolean delete(String id) {
        writeLock.lock();
        try {
            ensureOpen();
            Version current = versions().get(id);
            if (current == null || !current.alive()) {
                return false;
            }
            long v = current.v() + 1;
            append(LogRecord.del(id, v, now()));
            versions.put(id, new Version(v, false));
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    // ================================================================== lectures (COLLSCAN)

    @Override
    public Result<Optional<ObjectNode>> findById(String id) {
        long start = System.nanoTime();
        readLock.lock();
        try {
            ensureOpen();
            LogRecord[] last = {null};
            ScanResult scan = scan((offset, record) -> {
                if (record.id().equals(id)) {
                    last[0] = record;
                }
            });
            Optional<ObjectNode> doc = last[0] != null && last[0].isPut()
                    ? Optional.of(withVersion(last[0]))
                    : Optional.empty();
            return new Result<>(doc, scan.toStats(doc.isPresent() ? 1 : 0, start));
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public Result<List<ObjectNode>> find(Filter filter, int limit) {
        Filter f = filter == null ? Filter.all() : filter;
        long start = System.nanoTime();
        readLock.lock();
        try {
            ensureOpen();
            // On ne garde que les _id dont la dernière version vérifie le filtre : un put qui ne correspond plus,
            // ou un del, retire l'id. La mémoire dépend du nombre de résultats, pas de la taille de la collection.
            // On ne peut pas s'arrêter à "limit" : une ligne plus loin peut encore remplacer une version déjà vue.
            Map<String, LogRecord> matches = new LinkedHashMap<>();
            ScanResult scan = scan((offset, record) -> {
                matches.remove(record.id());
                if (record.isPut() && f.matches(record.doc())) {
                    matches.put(record.id(), record);
                }
            });
            List<ObjectNode> docs = matches.values().stream()
                    .limit(limit > 0 ? limit : Long.MAX_VALUE)
                    .map(FileDocumentStore::withVersion)
                    .toList();
            return new Result<>(docs, scan.toStats(docs.size(), start));
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public CollectionStats stats() {
        readLock.lock();
        try {
            ensureOpen();
            Map<String, Boolean> alive = new HashMap<>();
            ScanResult scan = scan((offset, record) -> alive.put(record.id(), record.isPut()));
            long live = alive.values().stream().filter(Boolean::booleanValue).count();
            return new CollectionStats(live, scan.lines(), scan.lines() - live, scan.corruptLines(), log.size());
        } finally {
            readLock.unlock();
        }
    }

    // ================================================================== compaction

    /**
     * Réécrit le fichier en ne gardant que la dernière version de chaque document vivant.
     * <ol>
     *   <li>passe 1 : offset de la dernière ligne de chaque {@code _id} ;</li>
     *   <li>passe 2 : copie octet pour octet de ces lignes (le CRC reste valide) dans {@code data.jsonl.compact.tmp} ;</li>
     *   <li>{@code force}, puis {@code Files.move(ATOMIC_MOVE)} sur {@code data.jsonl}.</li>
     * </ol>
     * Après un crash avant le renommage, le fichier d'origine est intact et le temporaire est supprimé à la
     * réouverture. Après le renommage, le nouveau fichier est complet.
     */
    @Override
    public CompactionReport compact() {
        long start = System.nanoTime();
        Path tmp = dir.resolve(COMPACT_TMP_FILE);
        writeLock.lock();
        try {
            ensureOpen();
            log.force();
            long bytesBefore = log.size();

            Map<String, LastLine> last = new HashMap<>();
            ScanResult pass1 = scan((offset, record) -> {
                LastLine previous = last.get(record.id());
                long v = previous == null ? record.version() : Math.max(previous.version(), record.version());
                last.put(record.id(), new LastLine(offset, v, record.isPut()));
            });
            long[] keep = last.values().stream().filter(LastLine::alive).mapToLong(LastLine::offset).sorted().toArray();

            try (FileChannel in = FileChannel.open(file, StandardOpenOption.READ);
                 OutputStream out = new BufferedOutputStream(Files.newOutputStream(tmp,
                         StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE), 1 << 16)) {
                int[] next = {0};
                LogScanner.scan(Channels.newInputStream(in), bytesBefore, (offset, buf, off, len) -> {
                    if (next[0] < keep.length && keep[next[0]] == offset) {
                        out.write(buf, off, len);
                        out.write('\n');
                        next[0]++;
                    }
                });
                if (next[0] != keep.length) {
                    throw new IOException("compaction : " + (keep.length - next[0]) + " ligne(s) introuvable(s)");
                }
            }
            log.replaceWith(tmp);

            Map<String, Version> table = new HashMap<>();
            last.forEach((id, line) -> {
                if (line.alive()) {
                    table.put(id, new Version(line.version(), true));
                }
            });
            versions = table;
            long micros = (System.nanoTime() - start) / 1_000;
            return new CompactionReport(pass1.lines(), keep.length, bytesBefore, log.size(), micros);
        } catch (IOException e) {
            deleteQuietly(tmp);
            versions = null;
            throw new DocDbException("compaction impossible pour " + name, e);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public void close() {
        writeLock.lock();
        try {
            if (!closed) {
                closed = true;
                log.close();
            }
        } catch (IOException e) {
            throw new DocDbException("fermeture impossible de " + name, e);
        } finally {
            writeLock.unlock();
        }
    }

    // ================================================================== interne

    /**
     * Lit tout le fichier ligne par ligne, avec un compteur placé sur le flux du fichier. Une ligne dont le CRC ou
     * le JSON est invalide est comptée, journalisée et ignorée. Appelé sous verrou (lecture ou écriture).
     */
    private ScanResult scan(RecordVisitor visitor) {
        long limit = log.size();
        long[] lines = {0};
        long[] corrupt = {0};
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
             CountingInputStream in = new CountingInputStream(Channels.newInputStream(channel))) {
            LogScanner.scan(in, limit, (offset, buf, off, len) -> {
                lines[0]++;
                LogRecord record;
                try {
                    record = codec.decode(buf, off, len);
                } catch (CorruptRecordException e) {
                    corrupt[0]++;
                    LOG.log(System.Logger.Level.WARNING,
                            () -> file + " : ligne ignorée à l'offset " + offset + " (" + e.getMessage() + ")");
                    return;
                }
                visitor.visit(offset, record);
            });
            return new ScanResult(in.count(), lines[0], corrupt[0], 1);
        } catch (IOException e) {
            throw new DocDbException("lecture impossible de " + file, e);
        }
    }

    /** Dernière ligne valide de {@code id} (COLLSCAN). */
    private LogRecord latestRecord(String id) {
        LogRecord[] last = {null};
        scan((offset, record) -> {
            if (record.id().equals(id)) {
                last[0] = record;
            }
        });
        return last[0];
    }

    /** Table des versions, construite par un parcours complet si besoin. Appelé sous verrou d'écriture. */
    private Map<String, Version> versions() {
        if (versions == null) {
            Map<String, Version> table = new HashMap<>();
            scan((offset, record) -> {
                Version previous = table.get(record.id());
                long v = previous == null ? record.version() : Math.max(previous.v(), record.version());
                table.put(record.id(), new Version(v, record.isPut()));
            });
            versions = table;
        }
        return versions;
    }

    private long append(LogRecord record) {
        try {
            return log.append(codec.encode(record));
        } catch (IOException e) {
            versions = null; // état du fichier inconnu : la table sera reconstruite
            throw new DocDbException("écriture impossible dans " + file, e);
        }
    }

    private long[] appendAll(List<byte[]> lines) {
        try {
            return log.appendAll(lines);
        } catch (IOException e) {
            versions = null;
            throw new DocDbException("écriture impossible dans " + file, e);
        }
    }

    private static long nextVersion(Version current) {
        return current == null ? 1 : current.v() + 1;
    }

    private ObjectNode prepareNew(ObjectNode doc) {
        if (doc == null) {
            throw new IllegalArgumentException("document obligatoire");
        }
        JsonNode rawId = doc.get(ID);
        String id = rawId == null || rawId.isNull() ? UUID.randomUUID().toString() : idOf(rawId);
        return withId(id, doc);
    }

    /** Copie le document avec {@code _id} en premier champ, sans {@code _v} (calculé par le moteur). */
    private ObjectNode withId(String id, ObjectNode doc) {
        ObjectNode copy = mapper.createObjectNode();
        copy.put(ID, id);
        for (Map.Entry<String, JsonNode> field : doc.properties()) {
            if (!field.getKey().equals(ID) && !field.getKey().equals(VERSION)) {
                copy.set(field.getKey(), field.getValue());
            }
        }
        return copy;
    }

    private static String idOf(JsonNode raw) {
        if ((raw.isTextual() || raw.isNumber()) && !raw.asText().isEmpty()) {
            return raw.asText();
        }
        throw new IllegalArgumentException("_id doit être une chaîne ou un nombre non vide");
    }

    /** Accepte {@code {"a":1}} ou {@code {"$set":{"a":1}}}. Refuse les autres opérateurs et tout changement d'{@code _id}. */
    private static ObjectNode normalizePatch(String id, ObjectNode patch) {
        if (patch == null) {
            throw new IllegalArgumentException("patch obligatoire");
        }
        JsonNode set = patch.get("$set");
        ObjectNode changes = patch;
        if (set != null) {
            if (patch.size() != 1 || !set.isObject()) {
                throw new IllegalArgumentException("seul l'opérateur $set est supporté");
            }
            changes = (ObjectNode) set;
        }
        changes = changes.deepCopy();
        for (Map.Entry<String, JsonNode> field : changes.properties()) {
            if (field.getKey().startsWith("$")) {
                throw new IllegalArgumentException("opérateur de mise à jour non supporté : " + field.getKey());
            }
        }
        JsonNode newId = changes.remove(ID);
        if (newId != null && !newId.asText().equals(id)) {
            throw new IllegalArgumentException("_id ne peut pas être modifié");
        }
        changes.remove(VERSION);
        return changes;
    }

    /** {@code $set} avec notation pointée : crée les objets intermédiaires manquants. */
    private static void setPath(ObjectNode root, String path, JsonNode value) {
        String[] segments = path.split("\\.", -1);
        ObjectNode current = root;
        for (int i = 0; i < segments.length; i++) {
            if (segments[i].isEmpty()) {
                throw new IllegalArgumentException("chemin invalide : '" + path + "'");
            }
            if (i == segments.length - 1) {
                current.set(segments[i], value);
                return;
            }
            JsonNode child = current.get(segments[i]);
            if (child == null || child.isNull()) {
                current = current.putObject(segments[i]);
            } else if (child instanceof ObjectNode object) {
                current = object;
            } else {
                throw new IllegalArgumentException("impossible de créer '" + path + "' : '" + segments[i] + "' n'est pas un objet");
            }
        }
    }

    /** Ajoute {@code _v} au document renvoyé, en {@code int} si possible, comme le ferait un parsing JSON. */
    private static ObjectNode withVersion(LogRecord record) {
        ObjectNode doc = record.doc();
        long v = record.version();
        if (v <= Integer.MAX_VALUE) {
            doc.put(VERSION, (int) v);
        } else {
            doc.put(VERSION, v);
        }
        return doc;
    }

    private void ensureOpen() {
        if (closed) {
            throw new DocDbException("collection fermée : " + name);
        }
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // la prochaine ouverture le supprimera
        }
    }
}
