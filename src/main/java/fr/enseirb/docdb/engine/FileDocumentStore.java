package fr.enseirb.docdb.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import fr.enseirb.docdb.engine.index.IndexEntry;
import fr.enseirb.docdb.engine.index.IndexManager;
import fr.enseirb.docdb.engine.index.IoStats;
import fr.enseirb.docdb.engine.query.QueryPlanner;
import fr.enseirb.docdb.engine.storage.AppendLog;
import fr.enseirb.docdb.engine.storage.CorruptRecordException;
import fr.enseirb.docdb.engine.storage.CountingInputStream;
import fr.enseirb.docdb.engine.storage.LogRecord;
import fr.enseirb.docdb.engine.storage.LogScanner;
import fr.enseirb.docdb.engine.storage.RecordCodec;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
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
 * Une collection stockée dans un fichier JSON Lines en ajout seul ({@code data.jsonl}), avec ses index.
 *
 * <h2>Écritures</h2>
 * Toute modification ajoute une ligne à la fin du fichier : {@code put} (nouvelle version complète du document)
 * ou {@code del} (tombstone). La version courante d'un {@code _id} est sa dernière ligne. {@code _v} augmente de 1
 * à chaque écriture du même {@code _id}, y compris quand on réinsère un id supprimé.
 * <p>
 * Après chaque ligne, les index sont mis à jour ({@link IndexManager#onWrite}). L'index primaire {@code _id} donne
 * la ligne courante d'un document : doublons, calcul de {@code _v} et lecture de la version à modifier se font
 * sans relire le fichier.
 *
 * <h2>Lectures</h2>
 * Le planificateur ({@link QueryPlanner}) choisit un IXSCAN (index puis lecture des seules lignes pointées, par
 * offset) ou un COLLSCAN (tout le fichier). Dans les deux cas le filtre est réévalué sur chaque document, et chaque
 * lecture renvoie un {@link QueryStats}. Si une ligne pointée par un index est corrompue, la requête repasse en
 * COLLSCAN (même résultat qu'à l'étape 1) et un avertissement conseille {@code reindex}.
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

    /** Canal de lecture partagé pour les lectures par offset (thread-safe en lecture positionnelle). */
    private FileChannel reader;
    private IndexManager indexes;
    private boolean closed;

    /** La dernière ligne d'un {@code _id}, vue par la passe 1 de la compaction. */
    private record LastLine(long offset, long version, boolean alive) {
    }

    @FunctionalInterface
    private interface RecordVisitor {
        void visit(long offset, LogRecord record);
    }

    private record ScanResult(long bytesRead, long lines, long corruptLines, int filesOpened) {
    }

    /** Une ligne pointée par un index est corrompue : la requête repasse en COLLSCAN. */
    private static final class CorruptPointer extends RuntimeException {
        CorruptPointer(String message) {
            super(message, null, false, false);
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
     * interrompue, retire une dernière ligne tronquée, puis ouvre les index (reconstruits s'ils manquent).
     */
    public static FileDocumentStore open(String name, Path dir, StoreOptions options, ObjectMapper mapper) {
        AppendLog log = null;
        try {
            Files.createDirectories(dir);
            if (Files.deleteIfExists(dir.resolve(COMPACT_TMP_FILE))) {
                LOG.log(System.Logger.Level.WARNING, () -> dir + " : compaction interrompue, fichier temporaire supprimé");
            }
            log = AppendLog.open(dir.resolve(DATA_FILE), options.fsync(), options.batchSize());
            FileDocumentStore store = new FileDocumentStore(name, dir, options, mapper, log);
            store.reader = FileChannel.open(store.file, StandardOpenOption.READ);
            store.indexes = IndexManager.open(dir, mapper, store.new Data(), options.indexLogThreshold());
            return store;
        } catch (IOException e) {
            if (log != null) {
                try {
                    log.close();
                } catch (IOException ignored) {
                    // déjà en erreur
                }
            }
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
            IndexManager.Pointer current = latest(id);
            if (current != null && !current.tombstone()) {
                throw new DuplicateIdException(id);
            }
            long v = current == null ? 1 : record(current).version() + 1;
            checkUnique(prepared, -1);
            write(List.of(LogRecord.put(id, v, now(), prepared)), new long[]{previous(current)});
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
            // tout le lot est validé avant d'écrire quoi que ce soit
            long[] versions = new long[ids.size()];
            long[] previous = new long[ids.size()];
            for (int i = 0; i < ids.size(); i++) {
                IndexManager.Pointer current = latest(ids.get(i));
                if (current != null && !current.tombstone()) {
                    throw new DuplicateIdException(ids.get(i));
                }
                versions[i] = current == null ? 1 : record(current).version() + 1;
                previous[i] = previous(current);
            }
            for (ObjectNode p : prepared) {
                checkUnique(p, -1);
            }
            indexes.checkUniqueWithin(prepared);

            long ts = now();
            int batch = options.batchSize();
            for (int from = 0; from < ids.size(); from += batch) {
                int to = Math.min(ids.size(), from + batch);
                List<LogRecord> records = new ArrayList<>(to - from);
                for (int i = from; i < to; i++) {
                    records.add(LogRecord.put(ids.get(i), versions[i], ts, prepared.get(i)));
                }
                long[] prev = new long[to - from];
                System.arraycopy(previous, from, prev, 0, to - from);
                write(records, prev);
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
            IndexManager.Pointer current = latest(id);
            if (current == null || current.tombstone()) {
                return false;
            }
            LogRecord latest = record(current); // l'index primaire donne l'offset : une seule ligne lue
            ObjectNode merged = latest.doc();
            for (Map.Entry<String, JsonNode> change : changes.properties()) {
                setPath(merged, change.getKey(), change.getValue());
            }
            checkUnique(merged, current.offset());
            write(List.of(LogRecord.put(id, latest.version() + 1, now(), merged)), new long[]{current.offset()});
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
            IndexManager.Pointer current = latest(id);
            if (current == null || current.tombstone()) {
                return false;
            }
            long v = record(current).version() + 1;
            checkUnique(prepared, current.offset());
            write(List.of(LogRecord.put(id, v, now(), prepared)), new long[]{current.offset()});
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
            IndexManager.Pointer current = latest(id);
            if (current == null || current.tombstone()) {
                return false;
            }
            long v = record(current).version() + 1;
            write(List.of(LogRecord.del(id, v, now())), new long[]{current.offset()});
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    // ================================================================== lectures

    @Override
    public Result<Optional<ObjectNode>> findById(String id) {
        long start = System.nanoTime();
        readLock.lock();
        try {
            ensureOpen();
            IoStats io = new IoStats();
            try {
                IndexManager.Pointer pointer = indexes.latest(id, io);
                Optional<ObjectNode> doc = Optional.empty();
                if (pointer != null && !pointer.tombstone()) {
                    LogRecord record = pointer.record() != null ? pointer.record()
                            : readAt(pointer.offset(), pointer.length(), io);
                    if (!record.id().equals(id) || !record.isPut()) {
                        throw new CorruptRecordException("l'index _id pointe vers une autre ligne");
                    }
                    doc = Optional.of(withVersion(record));
                }
                return new Result<>(doc, ixscanStats("_id", doc.isPresent() ? 1 : 0, io, start,
                        List.of("IXSCAN _id : recherche d'une clé")));
            } catch (CorruptRecordException | IOException e) {
                warnCorruptIndex(e.getMessage());
                Result<List<ObjectNode>> fallback = collscan(Filter.eq(ID, TextNode.valueOf(id)), 0, start, new IoStats(),
                        List.of("COLLSCAN : repli, index _id incohérent"));
                return new Result<>(fallback.value().stream().findFirst(), fallback.stats());
            }
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public Result<List<ObjectNode>> find(Filter filter, FindOptions options) {
        Filter f = filter == null ? Filter.all() : filter;
        FindOptions opts = options == null ? FindOptions.limit(0) : options;
        long start = System.nanoTime();
        readLock.lock();
        try {
            ensureOpen();
            IoStats io = new IoStats();
            QueryPlanner.Plan plan;
            try {
                plan = QueryPlanner.plan(f, indexes, opts, log.size(), io);
            } catch (IOException e) {
                throw new DocDbException("lecture d'index impossible pour " + name, e);
            }
            if (plan.kind() == QueryPlanner.Kind.IXSCAN) {
                try {
                    return ixscan(f, opts.limit(), plan, io, start);
                } catch (CorruptPointer e) {
                    warnCorruptIndex(e.getMessage());
                    List<String> considered = new ArrayList<>(plan.considered());
                    considered.add("COLLSCAN : repli, index " + plan.index().field() + " incohérent");
                    return collscan(f, opts.limit(), start, io, considered);
                }
            }
            return collscan(f, opts.limit(), start, io, plan.considered());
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

    // ================================================================== index

    @Override
    public boolean createIndex(String field, boolean unique) {
        writeLock.lock();
        try {
            ensureOpen();
            return indexes.create(field, unique);
        } catch (IOException e) {
            throw new DocDbException("création de l'index " + field + " impossible", e);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public boolean dropIndex(String field) {
        writeLock.lock();
        try {
            ensureOpen();
            return indexes.drop(field);
        } catch (IOException e) {
            throw new DocDbException("suppression de l'index " + field + " impossible", e);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public List<IndexInfo> indexes() {
        readLock.lock();
        try {
            ensureOpen();
            return indexes.info();
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public void reindex() {
        writeLock.lock();
        try {
            ensureOpen();
            indexes.rebuildAll();
        } catch (IOException e) {
            throw new DocDbException("reconstruction des index impossible pour " + name, e);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public void checkpoint() {
        writeLock.lock();
        try {
            ensureOpen();
            indexes.checkpoint();
        } catch (IOException e) {
            throw new DocDbException("fusion des index impossible pour " + name, e);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public WriteStats writeStats() {
        readLock.lock();
        try {
            ensureOpen();
            return new WriteStats(log.bytesWritten(), indexes.bytesWritten());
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
     *   <li>suppression des fichiers d'index (leurs offsets vont changer), {@code force}, puis
     *       {@code Files.move(ATOMIC_MOVE)} sur {@code data.jsonl} ;</li>
     *   <li>reconstruction des index sur le nouveau fichier.</li>
     * </ol>
     * Après un crash, le fichier de données est l'ancien ou le nouveau, complet ; les index manquants sont
     * reconstruits à la réouverture.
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
            indexes.deleteAllFiles();
            log.replaceWith(tmp);
            reopenReader();
            indexes.rebuildAll();
            long micros = (System.nanoTime() - start) / 1_000;
            return new CompactionReport(pass1.lines(), keep.length, bytesBefore, log.size(), micros);
        } catch (IOException e) {
            deleteQuietly(tmp);
            try {
                reopenReader();
                indexes.rebuildAll(); // les fichiers d'index ont pu être supprimés : on les refait sur le fichier en place
            } catch (IOException rebuild) {
                e.addSuppressed(rebuild);
            }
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
                try {
                    indexes.close();
                } finally {
                    try {
                        reader.close();
                    } finally {
                        log.close();
                    }
                }
            }
        } catch (IOException e) {
            throw new DocDbException("fermeture impossible de " + name, e);
        } finally {
            writeLock.unlock();
        }
    }

    // ================================================================== exécution des requêtes

    /** Lit les lignes pointées par l'index, dans l'ordre des offsets (donc dans l'ordre du fichier). */
    private Result<List<ObjectNode>> ixscan(Filter f, int limit, QueryPlanner.Plan plan, IoStats io, long start) {
        List<IndexEntry> entries = new ArrayList<>();
        try {
            plan.index().scan(plan.bounds(), io, e -> {
                if (!e.is(IndexEntry.TOMBSTONE)) {
                    entries.add(e);
                }
            });
        } catch (IOException e) {
            throw new DocDbException("lecture de l'index " + plan.index().field() + " impossible", e);
        }
        // un document multikey a plusieurs entrées : on ne lit chaque ligne qu'une fois
        entries.sort(Comparator.comparingLong(IndexEntry::offset));
        Map<String, LogRecord> matches = new LinkedHashMap<>();
        long previousOffset = -1;
        for (IndexEntry e : entries) {
            if (e.offset() == previousOffset) {
                continue;
            }
            previousOffset = e.offset();
            LogRecord record;
            try {
                record = readAt(e.offset(), e.length(), io);
            } catch (CorruptRecordException | IOException ex) {
                throw new CorruptPointer("ligne illisible à l'offset " + e.offset() + " (" + ex.getMessage() + ")");
            }
            if (record.isPut() && f.matches(record.doc())) {
                LogRecord seen = matches.get(record.id());
                if (seen == null || seen.version() < record.version()) {
                    matches.put(record.id(), record);
                }
                if (limit > 0 && matches.size() >= limit) {
                    break;
                }
            }
        }
        List<ObjectNode> docs = matches.values().stream().map(FileDocumentStore::withVersion).toList();
        return new Result<>(docs, ixscanStats(plan.index().field(), docs.size(), io, start, plan.considered()));
    }

    private QueryStats ixscanStats(String index, long returned, IoStats io, long start, List<String> considered) {
        long micros = (System.nanoTime() - start) / 1_000;
        return new QueryStats(QueryStats.IXSCAN, index, returned, io.keysExamined(), io.docsExamined(), io.bytes(),
                io.indexBytes(), io.filesTouched(), micros, considered);
    }

    /**
     * COLLSCAN : on ne garde que les {@code _id} dont la dernière version vérifie le filtre (un put qui ne correspond
     * plus, ou un del, retire l'id). On ne peut pas s'arrêter à {@code limit} : une ligne plus loin peut encore
     * remplacer une version déjà vue.
     */
    private Result<List<ObjectNode>> collscan(Filter f, int limit, long start, IoStats planning, List<String> considered) {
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
        long micros = (System.nanoTime() - start) / 1_000;
        int files = scan.filesOpened() + (planning.indexBytes() > 0 ? planning.filesTouched() : 0);
        QueryStats stats = new QueryStats(QueryStats.COLLSCAN, null, docs.size(), planning.keysExamined(), scan.lines(),
                scan.bytesRead() + planning.indexBytes(), planning.indexBytes(), files, micros, considered);
        return new Result<>(docs, stats);
    }

    // ================================================================== interne

    /** Écrit les lignes (un {@code write} et un {@code force} par lot), puis met à jour les index. */
    private void write(List<LogRecord> records, long[] previous) {
        List<byte[]> lines = new ArrayList<>(records.size());
        for (LogRecord r : records) {
            lines.add(codec.encode(r));
        }
        long[] offsets;
        try {
            offsets = lines.size() == 1 ? new long[]{log.append(lines.get(0))} : log.appendAll(lines);
        } catch (IOException e) {
            throw new DocDbException("écriture impossible dans " + file, e);
        }
        List<IndexManager.Write> writes = new ArrayList<>(records.size());
        for (int i = 0; i < records.size(); i++) {
            writes.add(new IndexManager.Write(records.get(i), previous[i], offsets[i], lines.get(i).length));
        }
        try {
            indexes.onWrite(writes);
        } catch (IOException e) {
            // data.jsonl est écrit : les index seront rattrapés depuis le fichier à la prochaine ouverture
            throw new DocDbException("mise à jour des index impossible pour " + name + " (rattrapés à la réouverture)", e);
        }
    }

    /** La ligne courante d'un {@code _id}. Si l'index primaire pointe vers une ligne illisible, il est reconstruit. */
    private IndexManager.Pointer latest(String id) {
        try {
            try {
                return indexes.latest(id, new IoStats());
            } catch (CorruptRecordException e) {
                warnCorruptIndex(e.getMessage());
                indexes.rebuildAll();
                return indexes.latest(id, new IoStats());
            }
        } catch (IOException | CorruptRecordException e) {
            throw new DocDbException("index _id illisible pour " + name, e);
        }
    }

    /** L'enregistrement d'un pointeur, lu si l'index n'a pas eu besoin de le lire. */
    private LogRecord record(IndexManager.Pointer pointer) {
        if (pointer.record() != null) {
            return pointer.record();
        }
        try {
            return readAt(pointer.offset(), pointer.length(), new IoStats());
        } catch (IOException | CorruptRecordException e) {
            throw new DocDbException("ligne illisible à l'offset " + pointer.offset() + " : lancez reindex", e);
        }
    }

    private void checkUnique(ObjectNode doc, long ownOffset) {
        try {
            indexes.checkUnique(doc, ownOffset);
        } catch (IOException | CorruptRecordException e) {
            throw new DocDbException("vérification d'un index unique impossible : lancez reindex", e);
        }
    }

    private static long previous(IndexManager.Pointer pointer) {
        return pointer == null ? -1 : pointer.offset();
    }

    /** Lit la ligne {@code [offset, offset + length)} (avec son {@code \n}) et la décode. */
    private LogRecord readAt(long offset, int length, IoStats io) throws IOException, CorruptRecordException {
        if (offset < 0 || length < 2 || offset + length > log.size()) {
            throw new CorruptRecordException("pointeur hors du fichier (offset " + offset + ", longueur " + length + ")");
        }
        ByteBuffer buffer = ByteBuffer.allocate(length);
        while (buffer.hasRemaining()) {
            if (reader.read(buffer, offset + buffer.position()) < 0) {
                throw new CorruptRecordException("fin de fichier inattendue");
            }
        }
        io.dataRead(DATA_FILE, length);
        byte[] bytes = buffer.array();
        if (bytes[length - 1] != '\n') {
            throw new CorruptRecordException("le pointeur ne tombe pas sur une ligne");
        }
        return codec.decode(bytes, 0, length - 1);
    }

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

    /** Accès aux données pour les index : lecture par offset et parcours à partir d'un offset. */
    private final class Data implements IndexManager.DataAccess {
        @Override
        public long size() {
            return log.size();
        }

        @Override
        public LogRecord read(long offset, int length, IoStats io) throws IOException, CorruptRecordException {
            return readAt(offset, length, io);
        }

        @Override
        public void scan(long from, IndexManager.LineVisitor visitor) throws IOException {
            long limit = log.size() - from;
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
                channel.position(from);
                LogScanner.scan(Channels.newInputStream(channel), limit, (offset, buf, off, len) -> {
                    LogRecord record;
                    try {
                        record = codec.decode(buf, off, len);
                    } catch (CorruptRecordException e) {
                        LOG.log(System.Logger.Level.WARNING,
                                () -> file + " : ligne ignorée à l'offset " + (from + offset) + " (" + e.getMessage() + ")");
                        record = null;
                    }
                    visitor.visit(from + offset, len + 1, record);
                });
            }
        }
    }

    private void reopenReader() throws IOException {
        reader.close();
        reader = FileChannel.open(file, StandardOpenOption.READ);
    }

    private void warnCorruptIndex(String detail) {
        LOG.log(System.Logger.Level.WARNING, () -> name + " : un index pointe vers une ligne illisible (" + detail
                + "), la requête repasse en COLLSCAN ; lancez reindex");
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
