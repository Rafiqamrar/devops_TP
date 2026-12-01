package fr.enseirb.docdb.engine.index;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import fr.enseirb.docdb.engine.DocDbException;
import fr.enseirb.docdb.engine.DuplicateKeyException;
import fr.enseirb.docdb.engine.Filter;
import fr.enseirb.docdb.engine.IndexInfo;
import fr.enseirb.docdb.engine.storage.CorruptRecordException;
import fr.enseirb.docdb.engine.storage.LogRecord;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Les index d'une collection : l'index primaire {@code _id} (toujours présent) et les index secondaires déclarés
 * dans {@code meta.json}.
 * <p>
 * {@code data.jsonl} est la source de vérité. Chaque index sait jusqu'où il le reflète (sa <em>couverture</em>). À
 * l'ouverture :
 * <ul>
 *   <li>tous les index sont à jour → rien à faire ;</li>
 *   <li>ils ont la même couverture mais {@code data.jsonl} est plus long (crash entre l'écriture d'une ligne et celle
 *       des journaux d'index) → on rejoue seulement la fin de {@code data.jsonl} ;</li>
 *   <li>un index est absent, corrompu ou décalé par rapport aux autres → on reconstruit tous les index en un
 *       parcours de {@code data.jsonl} (c'est aussi ce que fait la commande {@code reindex}).</li>
 * </ul>
 * L'index primaire garde une entrée par {@code _id}, y compris pour un document supprimé (entrée {@code TOMBSTONE}) :
 * c'est lui qui remplace la table des versions de l'étape 1 (doublons, calcul de {@code _v}).
 */
public final class IndexManager implements Closeable {

    /** Accès aux données de la collection, fourni par le stockage. */
    public interface DataAccess {
        long size();

        /** Lit et décode la ligne {@code [offset, offset + length)}. */
        LogRecord read(long offset, int length, IoStats io) throws IOException, CorruptRecordException;

        /** Parcourt les lignes à partir de {@code from} ; {@code record} vaut {@code null} pour une ligne corrompue. */
        void scan(long from, LineVisitor visitor) throws IOException;
    }

    @FunctionalInterface
    public interface LineVisitor {
        void visit(long offset, int length, LogRecord record) throws IOException;
    }

    /** La ligne courante d'un {@code _id} dans {@code data.jsonl}. {@code record} est {@code null} s'il n'a pas fallu la lire. */
    public record Pointer(IndexEntry entry, LogRecord record) {
        public long offset() {
            return entry.offset();
        }

        public int length() {
            return entry.length();
        }

        public boolean tombstone() {
            return entry.is(IndexEntry.TOMBSTONE);
        }
    }

    public static final String META_FILE = "meta.json";
    private static final Pattern FIELD = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_-]*(\\.[A-Za-z0-9_-]+)*");
    private static final System.Logger LOG = System.getLogger(IndexManager.class.getName());

    private final Path dir;
    private final ObjectMapper mapper;
    private final DataAccess data;
    private final int logThreshold;
    private final Index primary;
    private final Map<String, Index> secondaries = new LinkedHashMap<>();

    private IndexManager(Path dir, ObjectMapper mapper, DataAccess data, int logThreshold) {
        this.dir = dir;
        this.mapper = mapper;
        this.data = data;
        this.logThreshold = logThreshold;
        this.primary = new Index(dir, Index.PRIMARY, true);
    }

    public static IndexManager open(Path dir, ObjectMapper mapper, DataAccess data, int logThreshold) throws IOException {
        IndexManager manager = new IndexManager(dir, mapper, data, logThreshold);
        manager.readMeta();
        manager.reconcile();
        return manager;
    }

    // ================================================================== ouverture

    private void reconcile() throws IOException {
        long size = data.size();
        List<String> problems = new ArrayList<>();
        for (Index index : all()) {
            if (!index.open(size)) {
                problems.add(index.field() + " absent ou illisible");
            }
        }
        if (problems.isEmpty()) {
            long coverage = primary.coverage();
            for (Index index : secondaries.values()) {
                if (index.coverage() != coverage) {
                    problems.add(index.field() + " décalé");
                }
            }
        }
        if (!problems.isEmpty()) {
            if (size > 0) {
                LOG.log(System.Logger.Level.WARNING, () -> dir + " : index à reconstruire (" + String.join(", ", problems)
                        + "), parcours de data.jsonl");
            }
            rebuildAll();
        } else if (primary.coverage() < size) {
            long from = primary.coverage();
            LOG.log(System.Logger.Level.INFO, () -> dir + " : index en retard, rejoue data.jsonl depuis l'offset " + from);
            catchUp(from);
        }
    }

    /** Rejoue les lignes de {@code data.jsonl} à partir de {@code from}, comme si elles venaient d'être écrites. */
    private void catchUp(long from) throws IOException {
        data.scan(from, (offset, length, record) -> {
            if (record == null) {
                return;
            }
            Pointer previous;
            try {
                previous = latest(record.id(), new IoStats());
            } catch (CorruptRecordException e) {
                throw new IOException(e.getMessage(), e);
            }
            onWrite(List.of(new Write(record, previous == null ? -1 : previous.offset(), offset, length)));
        });
        checkpoint();
    }

    /** Dernière version de chaque {@code _id} vue par un parcours complet, avec ses entrées pour chaque index secondaire. */
    private record Latest(IndexEntry primaryEntry, List<List<IndexEntry>> secondaryEntries) {
    }

    /** Reconstruit tous les index en un seul parcours de {@code data.jsonl}. Les lignes corrompues sont ignorées. */
    public void rebuildAll() throws IOException {
        List<Index> secs = new ArrayList<>(secondaries.values());
        Map<String, Latest> latest = new HashMap<>();
        boolean[] multikey = new boolean[secs.size()];
        long size = data.size();
        data.scan(0, (offset, length, record) -> {
            if (record == null) {
                return;
            }
            List<List<IndexEntry>> perIndex = new ArrayList<>(secs.size());
            for (int i = 0; i < secs.size(); i++) {
                List<IndexEntry> entries = secs.get(i).entriesFor(record, offset, length);
                perIndex.add(entries);
                for (IndexEntry e : entries) {
                    multikey[i] |= e.is(IndexEntry.ARRAY);
                }
            }
            latest.put(record.id(), new Latest(primary.entriesFor(record, offset, length).get(0), perIndex));
        });
        List<IndexEntry> primaryEntries = new ArrayList<>(latest.size());
        List<List<IndexEntry>> secondaryEntries = new ArrayList<>();
        secs.forEach(s -> secondaryEntries.add(new ArrayList<>()));
        for (Latest l : latest.values()) {
            primaryEntries.add(l.primaryEntry());
            for (int i = 0; i < secs.size(); i++) {
                secondaryEntries.get(i).addAll(l.secondaryEntries().get(i));
            }
        }
        primary.rebuild(primaryEntries, size, false);
        for (int i = 0; i < secs.size(); i++) {
            Index index = secs.get(i);
            List<IndexEntry> entries = secondaryEntries.get(i);
            if (index.unique()) {
                entries.sort(IndexEntry.ORDER);
                findDuplicate(index, entries).ifPresent(d -> LOG.log(System.Logger.Level.WARNING,
                        () -> dir + " : l'index unique " + index.field() + " a des doublons dans les données : " + d.getMessage()));
            }
            index.rebuild(entries, size, multikey[i]);
        }
    }

    // ================================================================== administration

    /**
     * Crée un index secondaire : un parcours de {@code data.jsonl}, un tri, puis l'écriture du fichier trié.
     *
     * @return {@code false} si l'index existe déjà
     * @throws DuplicateKeyException si {@code unique} et que deux documents ont déjà la même valeur
     */
    public boolean create(String field, boolean unique) throws IOException {
        if (Index.PRIMARY.equals(field) || secondaries.containsKey(field)) {
            return false;
        }
        validateField(field);
        Index index = new Index(dir, field, unique);
        Map<String, List<IndexEntry>> latest = new HashMap<>();
        boolean[] multikey = {false};
        long size = data.size();
        data.scan(0, (offset, length, record) -> {
            if (record == null) {
                return;
            }
            List<IndexEntry> entries = index.entriesFor(record, offset, length);
            entries.forEach(e -> multikey[0] |= e.is(IndexEntry.ARRAY));
            latest.put(record.id(), entries);
        });
        List<IndexEntry> entries = new ArrayList<>();
        latest.values().forEach(entries::addAll);
        entries.sort(IndexEntry.ORDER);
        if (unique) {
            Optional<DuplicateKeyException> duplicate = findDuplicate(index, entries);
            if (duplicate.isPresent()) {
                throw duplicate.get();
            }
        }
        index.rebuild(entries, size, multikey[0]);
        secondaries.put(field, index);
        writeMeta();
        return true;
    }

    /** @return {@code false} si l'index n'existe pas. L'index primaire ne peut pas être supprimé. */
    public boolean drop(String field) throws IOException {
        if (Index.PRIMARY.equals(field)) {
            throw new IllegalArgumentException("l'index primaire _id ne peut pas être supprimé");
        }
        Index index = secondaries.remove(field);
        if (index == null) {
            return false;
        }
        writeMeta();
        index.deleteFiles();
        return true;
    }

    /** Supprime les fichiers de tous les index (avant de remplacer {@code data.jsonl} lors d'une compaction). */
    public void deleteAllFiles() throws IOException {
        for (Index index : all()) {
            index.deleteFiles();
        }
    }

    /** Fusionne tous les journaux d'index dans leurs fichiers triés. */
    public void checkpoint() throws IOException {
        for (Index index : all()) {
            index.merge();
        }
    }

    public List<IndexInfo> info() {
        return all().stream().map(Index::info).toList();
    }

    // ================================================================== écritures

    /** Une ligne écrite dans {@code data.jsonl}, qui remplace (ou non) la ligne {@code previousOffset}. */
    public record Write(LogRecord record, long previousOffset, long offset, int length) {
    }

    /** Met à jour tous les index pour ces lignes (un {@code write} par journal), puis fusionne si un journal est trop long. */
    public void onWrite(List<Write> writes) throws IOException {
        for (Index index : all()) {
            List<Index.Change> changes = new ArrayList<>(writes.size());
            for (Write w : writes) {
                changes.add(new Index.Change(w.previousOffset(), index.entriesFor(w.record(), w.offset(), w.length()),
                        w.offset(), w.length()));
            }
            index.apply(changes);
        }
        for (Index index : all()) {
            if (index.logEntries() >= logThreshold) {
                index.merge();
            }
        }
    }

    /**
     * La ligne courante d'un {@code _id} par l'index primaire, ou {@code null} s'il n'a jamais existé. Si la clé est
     * exacte, l'entrée suffit ; sinon (préfixe tronqué partagé par d'autres {@code _id}), on relit les candidats.
     */
    public Pointer latest(String id, IoStats io) throws IOException, CorruptRecordException {
        IndexKey.Key key = IndexKey.of(TextNode.valueOf(id));
        List<IndexEntry> candidates = primary.lookup(key.bytes(), io);
        if (candidates.isEmpty()) {
            return null;
        }
        candidates.sort(Comparator.comparingLong(IndexEntry::offset).reversed());
        if (key.exact()) {
            return new Pointer(candidates.get(0), null);
        }
        for (IndexEntry e : candidates) {
            LogRecord record = data.read(e.offset(), e.length(), io);
            if (record.id().equals(id)) {
                return new Pointer(e, record);
            }
        }
        return null;
    }

    /**
     * Vérifie les index uniques avant d'écrire {@code doc}.
     *
     * @param ownOffset ligne courante du document modifié (il peut garder sa propre valeur), -1 pour un insert
     */
    public void checkUnique(ObjectNode doc, long ownOffset) throws IOException, CorruptRecordException {
        for (Index index : secondaries.values()) {
            if (!index.unique()) {
                continue;
            }
            for (IndexKey.Key key : IndexKey.keysOf(doc, index.field())) {
                if (key.bytes()[0] == IndexKey.T_NULL) {
                    continue; // un document sans le champ n'est pas contraint
                }
                for (IndexEntry candidate : index.lookup(key.bytes(), new IoStats())) {
                    if (candidate.offset() == ownOffset) {
                        continue;
                    }
                    LogRecord other = data.read(candidate.offset(), candidate.length(), new IoStats());
                    boolean equal = (key.exact() && !candidate.is(IndexEntry.TRUNCATED))
                            || containsValue(other.doc(), index.field(), key.value());
                    if (equal) {
                        throw new DuplicateKeyException(index.field(), key.value().toString(), other.id());
                    }
                }
            }
        }
    }

    /** Vérifie les index uniques entre les documents d'un même lot. */
    public void checkUniqueWithin(List<ObjectNode> docs) {
        for (Index index : secondaries.values()) {
            if (!index.unique()) {
                continue;
            }
            Map<String, String> seen = new HashMap<>();
            for (ObjectNode doc : docs) {
                String id = doc.get(Index.PRIMARY).asText();
                for (IndexKey.Key key : IndexKey.keysOf(doc, index.field())) {
                    if (key.bytes()[0] == IndexKey.T_NULL) {
                        continue;
                    }
                    String previous = seen.putIfAbsent(IndexKey.canonical(key.value()), id);
                    if (previous != null && !previous.equals(id)) {
                        throw new DuplicateKeyException(index.field(), key.value().toString(), previous);
                    }
                }
            }
        }
    }

    // ================================================================== lectures (planificateur)

    /** L'index qui couvre ce champ, s'il existe ({@code _id} = l'index primaire). */
    public Optional<Index> indexFor(String field) {
        if (Index.PRIMARY.equals(field)) {
            return Optional.of(primary);
        }
        return Optional.ofNullable(secondaries.get(field));
    }

    public Index primary() {
        return primary;
    }

    /** Octets écrits par tous les index depuis l'ouverture (journaux + fichiers triés réécrits). */
    public long bytesWritten() {
        return all().stream().mapToLong(Index::bytesWritten).sum();
    }

    /** Nombre approximatif de documents (entrées de l'index primaire, tombstones compris). */
    public long approxDocs() {
        return primary.approxEntries();
    }

    @Override
    public void close() throws IOException {
        IOException failure = null;
        for (Index index : all()) {
            try {
                index.close();
            } catch (IOException e) {
                failure = failure == null ? e : failure;
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    // ================================================================== interne

    private List<Index> all() {
        List<Index> all = new ArrayList<>(secondaries.size() + 1);
        all.add(primary);
        all.addAll(secondaries.values());
        return all;
    }

    /** Cherche deux documents différents de même valeur dans des entrées triées ; relit les documents si la clé n'est pas exacte. */
    private Optional<DuplicateKeyException> findDuplicate(Index index, List<IndexEntry> sorted) throws IOException {
        int i = 0;
        while (i < sorted.size()) {
            int j = i + 1;
            while (j < sorted.size() && IndexKey.compare(sorted.get(j).key(), sorted.get(i).key()) == 0) {
                j++;
            }
            if (j - i > 1 && sorted.get(i).key()[0] != IndexKey.T_NULL) {
                Map<String, String> seen = new HashMap<>();
                for (int k = i; k < j; k++) {
                    IndexEntry e = sorted.get(k);
                    LogRecord record;
                    try {
                        record = data.read(e.offset(), e.length(), new IoStats());
                    } catch (CorruptRecordException ex) {
                        continue;
                    }
                    for (IndexKey.Key key : IndexKey.keysOf(record.doc(), index.field())) {
                        if (IndexKey.compare(key.bytes(), e.key()) != 0) {
                            continue;
                        }
                        String previous = seen.putIfAbsent(IndexKey.canonical(key.value()), record.id());
                        if (previous != null && !previous.equals(record.id())) {
                            return Optional.of(new DuplicateKeyException(index.field(), key.value().toString(),
                                    previous + " et " + record.id()));
                        }
                    }
                }
            }
            i = j;
        }
        return Optional.empty();
    }

    private static boolean containsValue(JsonNode doc, String field, JsonNode value) {
        JsonNode actual = Filter.valueAt(doc, field);
        if (actual == null) {
            return false;
        }
        if (actual.isArray()) {
            for (JsonNode element : actual) {
                if (Filter.sameValue(element, value)) {
                    return true;
                }
            }
            return false;
        }
        return Filter.sameValue(actual, value);
    }

    private static void validateField(String field) {
        if (!FIELD.matcher(field).matches() || field.getBytes(StandardCharsets.UTF_8).length > SortedIndexFile.FIELD_BYTES) {
            throw new IllegalArgumentException("nom de champ invalide pour un index : '" + field
                    + "' (lettres, chiffres, _ et -, notation pointée, 32 octets max)");
        }
    }

    private void readMeta() throws IOException {
        Path meta = dir.resolve(META_FILE);
        if (!Files.exists(meta)) {
            return;
        }
        JsonNode root;
        try {
            root = mapper.readTree(meta.toFile());
        } catch (IOException e) {
            throw new DocDbException(meta + " illisible : " + e.getMessage(), e);
        }
        for (JsonNode spec : root.path("indexes")) {
            String field = spec.path("field").asText();
            validateField(field);
            secondaries.put(field, new Index(dir, field, spec.path("unique").asBoolean(false)));
        }
    }

    /** Écrit {@code meta.json} de façon atomique (fichier temporaire puis renommage). */
    private void writeMeta() throws IOException {
        ObjectNode root = mapper.createObjectNode();
        root.put("version", 1);
        ArrayNode indexes = root.putArray("indexes");
        for (Index index : secondaries.values()) {
            indexes.addObject().put("field", index.field()).put("unique", index.unique());
        }
        Path meta = dir.resolve(META_FILE);
        Path tmp = dir.resolve(META_FILE + ".tmp");
        Files.write(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(root));
        Files.move(tmp, meta, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
