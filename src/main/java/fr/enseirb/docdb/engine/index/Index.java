package fr.enseirb.docdb.engine.index;

import com.fasterxml.jackson.databind.node.TextNode;
import fr.enseirb.docdb.engine.IndexInfo;
import fr.enseirb.docdb.engine.storage.LogRecord;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.function.Consumer;

/**
 * Un index sur un champ, organisé comme un petit LSM :
 * <ul>
 *   <li><b>{@code <champ>.idx}</b> : le fichier trié, sur disque (dichotomie) ;</li>
 *   <li><b>{@code <champ>.idx.log}</b> : le journal des écritures depuis la dernière fusion ;</li>
 *   <li><b>memtable</b> : les entrées du journal, triées en mémoire ({@link ConcurrentSkipListSet}) ;</li>
 *   <li><b>offsets morts</b> : les lignes de données qui ne sont plus la version courante d'un document.</li>
 * </ul>
 * Une lecture fusionne le fichier (moins les offsets morts) et le memtable. Quand le journal dépasse un seuil, on
 * écrit un nouveau fichier trié et on vide le journal. Le fichier et le journal sont la source de vérité ; le
 * memtable n'est qu'un cache, reconstruit en relisant le journal à l'ouverture.
 * <p>
 * Les écritures sont appelées sous le verrou d'écriture de la collection, les lectures sous son verrou de lecture.
 */
public final class Index implements Closeable {

    public static final String PRIMARY = "_id";

    private static final System.Logger LOG = System.getLogger(Index.class.getName());

    /**
     * Une plage de clés {@code [lo, hi]}. Une borne exclusive ({@code $gt}, {@code $lt}) n'écarte que les entrées de
     * clé exacte égale à la borne : une clé tronquée égale peut cacher une valeur plus grande, elle est relue.
     */
    public record Range(byte[] lo, byte[] hi, boolean loExclusive, boolean hiExclusive) {
        public Range(byte[] lo, byte[] hi) {
            this(lo, hi, false, false);
        }

        boolean excludes(IndexEntry e) {
            if (e.is(IndexEntry.TRUNCATED)) {
                return false;
            }
            return (loExclusive && IndexKey.compare(e.key(), lo) == 0) || (hiExclusive && IndexKey.compare(e.key(), hi) == 0);
        }
    }

    /** Une plage, avec les positions correspondantes dans le fichier trié : entrées {@code [from, to)}. */
    public record Bounds(Range range, long from, long to) {
    }

    /** Une modification : la ligne {@code offset} remplace la ligne {@code deadOffset} (ou -1 pour un nouveau document). */
    record Change(long deadOffset, List<IndexEntry> live, long offset, int length) {
    }

    private final String field;
    private final boolean unique;
    private final boolean primary;
    private final Path filePath;
    private final Path logPath;

    private SortedIndexFile file;
    private IndexLog log;
    private final ConcurrentSkipListSet<IndexEntry> memtable = new ConcurrentSkipListSet<>(IndexEntry.ORDER);
    private final Map<Long, List<IndexEntry>> memtableByOffset = new HashMap<>();
    private final Set<Long> dead = ConcurrentHashMap.newKeySet();
    private volatile long coverage;
    private volatile boolean multikey;
    /** Octets écrits par cet index depuis l'ouverture : fichiers triés réécrits + journal (journaux déjà fermés compris). */
    private long bytesWritten;

    Index(Path dir, String field, boolean unique) {
        this.field = field;
        this.unique = unique || PRIMARY.equals(field);
        this.primary = PRIMARY.equals(field);
        this.filePath = dir.resolve(field + ".idx");
        this.logPath = dir.resolve(field + ".idx.log");
    }

    public String field() {
        return field;
    }

    public boolean unique() {
        return unique;
    }

    public boolean primary() {
        return primary;
    }

    public boolean multikey() {
        return multikey;
    }

    /** Fin de la dernière ligne de {@code data.jsonl} reflétée par cet index. */
    long coverage() {
        return coverage;
    }

    long logEntries() {
        return log == null ? 0 : log.entries();
    }

    /** Nombre approximatif d'entrées vivantes (fichier + memtable − offsets morts). */
    public long approxEntries() {
        long fileCount = file == null ? 0 : file.count();
        return Math.max(0, fileCount + memtable.size() - dead.size());
    }

    // ================================================================== ouverture, reconstruction

    /** Ouvre le fichier trié et rejoue le journal. {@code false} si l'index est absent ou corrompu : il faut le reconstruire. */
    boolean open(long dataSize) {
        closeQuietly();
        try {
            file = SortedIndexFile.open(filePath, field);
            if (file.coveredUpTo() > dataSize) {
                throw new CorruptIndexException(filePath + " couvre " + file.coveredUpTo()
                        + " octets mais data.jsonl n'en a que " + dataSize);
            }
            multikey = file.header().multikey();
            log = IndexLog.open(logPath);
            IndexLog.Replay replay = log.replay(file.coveredUpTo(), dataSize);
            replay.applied().forEach(this::applyEntry);
            coverage = replay.coverage();
            return true;
        } catch (NoSuchFileException e) {
            closeQuietly();
            return false;
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, () -> filePath + " illisible (" + e.getMessage() + ")");
            closeQuietly();
            return false;
        }
    }

    /** Remplace tout le contenu de l'index par {@code entries} (non triées), à jour jusqu'à {@code coveredUpTo}. */
    void rebuild(List<IndexEntry> entries, long coveredUpTo, boolean isMultikey) throws IOException {
        closeQuietly();
        entries.sort(IndexEntry.ORDER);
        long written = SortedIndexFile.write(filePath, field, unique, isMultikey, coveredUpTo, entries.iterator());
        bytesWritten += SortedIndexFile.HEADER_SIZE + written * IndexEntry.SIZE;
        file = SortedIndexFile.open(filePath, field);
        log = IndexLog.open(logPath);
        log.reset();
        memtable.clear();
        memtableByOffset.clear();
        dead.clear();
        coverage = coveredUpTo;
        multikey = isMultikey;
    }

    /** Fusionne le journal dans un nouveau fichier trié (écrit à côté, puis renommé), puis vide le journal. */
    void merge() throws IOException {
        if (log.entries() == 0) {
            return;
        }
        Iterator<IndexEntry> fromFile = new Filtered(file.iterator());
        long written = SortedIndexFile.write(filePath, field, unique, multikey, coverage, new Merged(fromFile, memtable.iterator()));
        bytesWritten += SortedIndexFile.HEADER_SIZE + written * IndexEntry.SIZE;
        SortedIndexFile merged = SortedIndexFile.open(filePath, field);
        file.close();
        file = merged;
        log.reset();
        memtable.clear();
        memtableByOffset.clear();
        dead.clear();
    }

    void deleteFiles() throws IOException {
        closeQuietly();
        Files.deleteIfExists(filePath);
        Files.deleteIfExists(logPath);
        memtable.clear();
        memtableByOffset.clear();
        dead.clear();
    }

    // ================================================================== écritures

    /** Les entrées que produit une ligne de données pour cet index. */
    List<IndexEntry> entriesFor(LogRecord record, long offset, int length) {
        if (primary) {
            IndexKey.Key key = IndexKey.of(TextNode.valueOf(record.id()));
            int flags = (record.isPut() ? 0 : IndexEntry.TOMBSTONE) | (key.exact() ? 0 : IndexEntry.TRUNCATED);
            return List.of(new IndexEntry(key.bytes(), offset, length, flags));
        }
        if (!record.isPut()) {
            return List.of();
        }
        boolean array = IndexKey.isArray(record.doc(), field);
        List<IndexEntry> entries = new ArrayList<>();
        for (IndexKey.Key key : IndexKey.keysOf(record.doc(), field)) {
            int flags = (key.exact() ? 0 : IndexEntry.TRUNCATED) | (array ? IndexEntry.ARRAY : 0);
            entries.add(new IndexEntry(key.bytes(), offset, length, flags));
        }
        return entries;
    }

    /** Ajoute les groupes au journal (un seul {@code write}), puis met à jour le memtable. */
    void apply(List<Change> changes) throws IOException {
        List<IndexEntry> groups = new ArrayList<>();
        for (Change c : changes) {
            if (c.deadOffset() >= 0) {
                groups.add(IndexEntry.dead(c.deadOffset()));
            }
            groups.addAll(c.live());
            groups.add(IndexEntry.mark(c.offset(), c.length()));
        }
        log.append(groups);
        bytesWritten += (long) groups.size() * IndexEntry.SIZE;
        for (Change c : changes) {
            if (c.deadOffset() >= 0) {
                applyEntry(IndexEntry.dead(c.deadOffset()));
            }
            c.live().forEach(this::applyEntry);
            coverage = c.offset() + c.length();
        }
    }

    private void applyEntry(IndexEntry e) {
        if (e.is(IndexEntry.DEAD)) {
            // les entrées d'une ligne sont soit dans le memtable (écrites depuis la dernière fusion), soit dans le fichier
            List<IndexEntry> fromLog = memtableByOffset.remove(e.offset());
            if (fromLog != null) {
                fromLog.forEach(memtable::remove);
            } else {
                dead.add(e.offset());
            }
        } else {
            memtable.add(e);
            memtableByOffset.computeIfAbsent(e.offset(), o -> new ArrayList<>(1)).add(e);
            if (e.is(IndexEntry.ARRAY)) {
                multikey = true;
            }
        }
    }

    // ================================================================== lectures

    /** Les entrées vivantes d'une clé : dichotomie dans le fichier, puis lecture des entrées égales, plus le memtable. */
    public List<IndexEntry> lookup(byte[] key, IoStats io) throws IOException {
        List<IndexEntry> out = new ArrayList<>();
        if (file.count() > 0) {
            long from = file.lowerBound(key, io);
            long read = file.readWhile(from, key, io, e -> {
                if (!dead.contains(e.offset())) {
                    out.add(e);
                }
            });
            io.keysExamined(read);
        }
        int fromMemtable = 0;
        for (IndexEntry e : memtable.subSet(IndexEntry.lowest(key), true, IndexEntry.highest(key), true)) {
            out.add(e);
            fromMemtable++;
        }
        io.keysExamined(fromMemtable);
        return out;
    }

    /**
     * Positions des plages dans le fichier trié (deux dichotomies par plage) et nombre de clés estimé.
     * C'est la statistique de cardinalité du planificateur.
     */
    public long estimate(List<Range> ranges, IoStats io, List<Bounds> out) throws IOException {
        long keys = 0;
        for (Range r : ranges) {
            long from = 0;
            long to = 0;
            if (file.count() > 0) {
                from = file.lowerBound(r.lo(), io);
                to = Math.max(from, file.upperBound(r.hi(), io));
            }
            out.add(new Bounds(r, from, to));
            keys += (to - from) + memtable.subSet(IndexEntry.lowest(r.lo()), true, IndexEntry.highest(r.hi()), true).size();
        }
        return keys;
    }

    /** Toutes les entrées vivantes des plages (fichier puis memtable). */
    public void scan(List<Bounds> bounds, IoStats io, Consumer<IndexEntry> sink) throws IOException {
        for (Bounds b : bounds) {
            if (b.to() > b.from()) {
                file.read(b.from(), b.to(), io, e -> {
                    if (!dead.contains(e.offset()) && !b.range().excludes(e)) {
                        sink.accept(e);
                    }
                });
                io.keysExamined(b.to() - b.from());
            }
            int fromMemtable = 0;
            for (IndexEntry e : memtable.subSet(IndexEntry.lowest(b.range().lo()), true,
                    IndexEntry.highest(b.range().hi()), true)) {
                if (!b.range().excludes(e)) {
                    sink.accept(e);
                }
                fromMemtable++;
            }
            io.keysExamined(fromMemtable);
        }
    }

    long bytesWritten() {
        return bytesWritten;
    }

    public String fileName() {
        return filePath.getFileName().toString();
    }

    public IndexInfo info() {
        return new IndexInfo(field, unique, multikey, file == null ? 0 : file.count(), logEntries(),
                file == null ? 0 : file.sizeBytes());
    }

    @Override
    public void close() throws IOException {
        IOException failure = null;
        if (log != null) {
            try {
                log.close();
            } catch (IOException e) {
                failure = e;
            }
            log = null;
        }
        if (file != null) {
            try {
                file.close();
            } catch (IOException e) {
                failure = failure == null ? e : failure;
            }
            file = null;
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void closeQuietly() {
        try {
            close();
        } catch (IOException ignored) {
            // on rouvre ou on reconstruit juste après
        }
    }

    /** Entrées du fichier trié, sans celles dont l'offset est mort. */
    private final class Filtered implements Iterator<IndexEntry> {
        private final Iterator<IndexEntry> source;
        private IndexEntry next;

        Filtered(Iterator<IndexEntry> source) {
            this.source = source;
            advance();
        }

        private void advance() {
            next = null;
            while (source.hasNext()) {
                IndexEntry e = source.next();
                if (!dead.contains(e.offset())) {
                    next = e;
                    return;
                }
            }
        }

        @Override
        public boolean hasNext() {
            return next != null;
        }

        @Override
        public IndexEntry next() {
            if (next == null) {
                throw new NoSuchElementException();
            }
            IndexEntry e = next;
            advance();
            return e;
        }
    }

    /** Fusion de deux suites triées par {@link IndexEntry#ORDER}. */
    private static final class Merged implements Iterator<IndexEntry> {
        private final Iterator<IndexEntry> a;
        private final Iterator<IndexEntry> b;
        private IndexEntry nextA;
        private IndexEntry nextB;

        Merged(Iterator<IndexEntry> a, Iterator<IndexEntry> b) {
            this.a = a;
            this.b = b;
            nextA = a.hasNext() ? a.next() : null;
            nextB = b.hasNext() ? b.next() : null;
        }

        @Override
        public boolean hasNext() {
            return nextA != null || nextB != null;
        }

        @Override
        public IndexEntry next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            IndexEntry out;
            if (nextB == null || (nextA != null && IndexEntry.ORDER.compare(nextA, nextB) <= 0)) {
                out = nextA;
                nextA = a.hasNext() ? a.next() : null;
            } else {
                out = nextB;
                nextB = b.hasNext() ? b.next() : null;
            }
            return out;
        }
    }
}
