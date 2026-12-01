package fr.enseirb.docdb.engine.partition;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.engine.CollectionStats;
import fr.enseirb.docdb.engine.CompactionReport;
import fr.enseirb.docdb.engine.DocDbException;
import fr.enseirb.docdb.engine.DocumentStore;
import fr.enseirb.docdb.engine.DuplicateIdException;
import fr.enseirb.docdb.engine.FileDocumentStore;
import fr.enseirb.docdb.engine.Filter;
import fr.enseirb.docdb.engine.FindOptions;
import fr.enseirb.docdb.engine.IndexInfo;
import fr.enseirb.docdb.engine.Patch;
import fr.enseirb.docdb.engine.QueryStats;
import fr.enseirb.docdb.engine.Result;
import fr.enseirb.docdb.engine.StoreOptions;
import fr.enseirb.docdb.engine.WriteStats;
import fr.enseirb.docdb.engine.index.IndexManager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.stream.Stream;

/**
 * Une collection découpée en partitions selon une clé (étape 3).
 * <pre>
 * collections/posts/
 *   meta.json        {"partitioning": {"strategy":"hash","key":"OwnerUserId","partitions":8}, "indexes": [...]}
 *   p00/ … p07/      une partition = un FileDocumentStore : son data.jsonl et ses propres index
 *   p_null/          les documents sans la clé
 *   _id_global/      l'index global _id → partition (une petite collection {_id, p} et son index _id.idx)
 * </pre>
 * <ul>
 *   <li><b>Écriture</b> : la stratégie donne la partition du document. L'index global est écrit <em>avant</em> la
 *       partition : tout document vivant y a une entrée, et une entrée sans document (écriture interrompue) est
 *       simplement ignorée. Il garantit aussi l'unicité de {@code _id} dans toute la collection.</li>
 *   <li><b>Lecture</b> : seules les partitions que la stratégie retient sont lues (<em>partition pruning</em>) ; sans
 *       condition sur la clé, toutes, en parallèle (<em>scatter-gather</em>, threads virtuels), puis fusion et
 *       {@code limit}. Chaque partition choisit son plan avec ses propres index. Une lecture par {@code _id} passe par
 *       l'index global : une seule partition lue.</li>
 *   <li><b>Changement de clé</b> : un update qui change la clé de partition <em>déplace</em> le document : l'index global
 *       note l'ancienne et la nouvelle partition, la nouvelle copie est écrite (version + 1), puis l'ancienne est
 *       supprimée. Si un crash interrompt le déplacement, les lectures gardent la copie de plus grande version et la
 *       prochaine écriture du document efface la copie restante.</li>
 * </ul>
 * Comme dans MongoDB, un index unique n'est pas permis sur une collection partitionnée : il ne serait vérifié que dans
 * chaque partition.
 */
public final class PartitionedCollection implements DocumentStore {

    public static final String META_FILE = "meta.json";
    public static final String ROUTING_DIR = "_id_global";
    private static final String ROUTE_PARTITION = "p";
    private static final String ROUTE_FROM = "from";
    private static final String ID = FileDocumentStore.ID;
    private static final String VERSION = FileDocumentStore.VERSION;

    private final String name;
    private final Path dir;
    private final StoreOptions options;
    private final ObjectMapper mapper;
    private final PartitionStrategy strategy;
    private final List<String> indexFields;
    private final Map<String, FileDocumentStore> partitions = new ConcurrentHashMap<>();
    private final FileDocumentStore routing;
    private final Lock readLock;
    private final Lock writeLock;
    private volatile boolean closed;

    /** Une copie vivante d'un document dans une partition. */
    private record Copy(String partition, FileDocumentStore store, ObjectNode doc) {
        long version() {
            return doc.get(VERSION).asLong();
        }
    }

    /** Où se trouve un document : sa copie courante (plus grande version) et d'éventuelles copies restantes d'un déplacement interrompu. */
    private record Location(Copy current, List<Copy> stale, boolean moving) {
    }

    private PartitionedCollection(String name, Path dir, StoreOptions options, ObjectMapper mapper,
                                  PartitionStrategy strategy, List<String> indexFields) {
        this.name = name;
        this.dir = dir;
        this.options = options;
        this.mapper = mapper;
        this.strategy = strategy;
        this.indexFields = new ArrayList<>(indexFields);
        this.routing = FileDocumentStore.open(name + "/" + ROUTING_DIR, dir.resolve(ROUTING_DIR), options, mapper);
        ReentrantReadWriteLock rw = new ReentrantReadWriteLock();
        this.readLock = rw.readLock();
        this.writeLock = rw.writeLock();
    }

    /** {@code true} si le dossier contient une collection partitionnée ({@code meta.json} avec {@code partitioning}). */
    public static boolean isPartitioned(Path dir) {
        Path meta = dir.resolve(META_FILE);
        if (!Files.exists(meta)) {
            return false;
        }
        try {
            return new ObjectMapper().readTree(meta.toFile()).has("partitioning");
        } catch (IOException e) {
            throw new DocDbException(meta + " illisible : " + e.getMessage(), e);
        }
    }

    /** Crée une collection partitionnée vide. Refuse un dossier qui contient déjà des données. */
    public static PartitionedCollection create(String name, Path dir, PartitionStrategy strategy, StoreOptions options,
                                               ObjectMapper mapper) {
        try {
            if (Files.isDirectory(dir)) {
                try (Stream<Path> entries = Files.list(dir)) {
                    if (entries.findAny().isPresent()) {
                        throw new IllegalArgumentException("la collection " + name + " existe déjà (" + dir + ")");
                    }
                }
            }
            Files.createDirectories(dir);
            writeMeta(dir, mapper, strategy, List.of());
        } catch (IOException e) {
            throw new DocDbException("création impossible de la collection " + name, e);
        }
        return open(name, dir, options, mapper);
    }

    public static PartitionedCollection open(String name, Path dir, StoreOptions options, ObjectMapper mapper) {
        JsonNode meta;
        try {
            meta = mapper.readTree(dir.resolve(META_FILE).toFile());
        } catch (IOException e) {
            throw new DocDbException(dir.resolve(META_FILE) + " illisible : " + e.getMessage(), e);
        }
        PartitionStrategy strategy = PartitionStrategy.fromJson(meta.path("partitioning"));
        List<String> fields = new ArrayList<>();
        meta.path("indexes").forEach(i -> fields.add(i.path("field").asText()));
        return new PartitionedCollection(name, dir, options, mapper, strategy, fields);
    }

    public PartitionStrategy strategy() {
        return strategy;
    }

    // ================================================================== écritures

    @Override
    public String insert(ObjectNode doc) {
        ObjectNode prepared = withId(doc);
        String id = prepared.get(ID).asText();
        String target = partitionOf(prepared);
        writeLock.lock();
        try {
            ensureOpen();
            claim(id, target);
            partition(target, true).insert(prepared);
            return id;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public List<String> insertMany(List<ObjectNode> docs) {
        List<ObjectNode> prepared = new ArrayList<>(docs.size());
        List<String> ids = new ArrayList<>(docs.size());
        List<String> targets = new ArrayList<>(docs.size());
        Set<String> seen = new HashSet<>();
        for (ObjectNode doc : docs) {
            ObjectNode p = withId(doc);
            String id = p.get(ID).asText();
            if (!seen.add(id)) {
                throw new DuplicateIdException(id);
            }
            prepared.add(p);
            ids.add(id);
            targets.add(partitionOf(p));
        }
        writeLock.lock();
        try {
            ensureOpen();
            List<ObjectNode> routes = new ArrayList<>(ids.size());
            for (int i = 0; i < ids.size(); i++) {
                routes.add(route(ids.get(i), targets.get(i), null));
            }
            try {
                routing.insertMany(routes); // cas normal : un seul lot, validé avant d'écrire
            } catch (DuplicateIdException e) {
                // un _id a déjà une entrée (document vivant, ou entrée laissée par une écriture interrompue) : un par un
                for (int i = 0; i < ids.size(); i++) {
                    claim(ids.get(i), targets.get(i));
                }
            }
            Map<String, List<ObjectNode>> byPartition = new LinkedHashMap<>();
            for (int i = 0; i < ids.size(); i++) {
                byPartition.computeIfAbsent(targets.get(i), t -> new ArrayList<>()).add(prepared.get(i));
            }
            byPartition.forEach((p, group) -> partition(p, true).insertMany(group));
            return ids;
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public boolean update(String id, ObjectNode patch) {
        ObjectNode changes = Patch.normalize(id, patch);
        writeLock.lock();
        try {
            ensureOpen();
            Location loc = locate(id);
            if (loc == null) {
                return false;
            }
            ObjectNode merged = loc.current().doc().deepCopy();
            merged.remove(VERSION);
            Patch.apply(merged, changes);
            writeAt(id, loc, partitionOf(merged), merged, () -> loc.current().store().update(id, changes));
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
        if (givenId != null && !givenId.isNull() && !givenId.asText().equals(id)) {
            throw new IllegalArgumentException("_id ne peut pas être modifié (" + id + " → " + givenId.asText() + ")");
        }
        writeLock.lock();
        try {
            ensureOpen();
            Location loc = locate(id);
            if (loc == null) {
                return false;
            }
            ObjectNode replacement = doc.deepCopy();
            replacement.put(ID, id);
            replacement.remove(VERSION);
            writeAt(id, loc, partitionOf(replacement), replacement, () -> loc.current().store().replace(id, doc));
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
            Location loc = locate(id);
            if (loc == null) {
                return false;
            }
            // la partition d'abord, l'index global ensuite : il ne doit jamais manquer un document vivant
            loc.current().store().delete(id);
            loc.stale().forEach(c -> c.store().delete(id));
            routing.delete(id);
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    /** Écrit la nouvelle version : sur place si la clé ne change pas de partition, sinon par un déplacement. */
    private void writeAt(String id, Location loc, String target, ObjectNode newDoc, Runnable inPlace) {
        if (target.equals(loc.current().partition())) {
            inPlace.run();
            if (!loc.stale().isEmpty() || loc.moving()) {
                loc.stale().forEach(c -> c.store().delete(id));
                routing.replace(id, route(id, target, null));
            }
        } else {
            move(id, loc, target, newDoc);
        }
    }

    /**
     * Déplace un document dont la clé de partition a changé. L'ordre compte en cas de crash :
     * <ol>
     *   <li>l'index global connaît les deux partitions ({@code from}) ;</li>
     *   <li>la nouvelle copie est écrite, avec une version supérieure ;</li>
     *   <li>l'ancienne copie est supprimée ;</li>
     *   <li>l'index global ne garde que la nouvelle partition.</li>
     * </ol>
     * Interrompu entre 2 et 3, il reste deux copies : les lectures gardent celle de plus grande version, et la prochaine
     * écriture du document supprime l'autre.
     */
    private void move(String id, Location loc, String target, ObjectNode newDoc) {
        String from = loc.current().partition();
        routing.replace(id, route(id, target, from));
        partition(target, true).putVersion(id, newDoc, loc.current().version() + 1);
        loc.current().store().delete(id);
        for (Copy stale : loc.stale()) {
            if (!stale.partition().equals(target)) {
                stale.store().delete(id);
            }
        }
        routing.replace(id, route(id, target, null));
    }

    /** Réserve {@code id} dans l'index global, ou refuse si le document existe déjà. */
    private void claim(String id, String target) {
        try {
            routing.insert(route(id, target, null));
        } catch (DuplicateIdException e) {
            if (locate(id) != null) {
                throw e;
            }
            routing.replace(id, route(id, target, null)); // entrée laissée par une écriture interrompue
        }
    }

    /** Les copies vivantes d'un document, par l'index global ; {@code null} s'il n'existe pas. */
    private Location locate(String id) {
        Optional<ObjectNode> route = routing.findById(id).value();
        if (route.isEmpty()) {
            return null;
        }
        List<Copy> alive = new ArrayList<>();
        for (String p : routePartitions(route.get())) {
            FileDocumentStore store = partition(p, false);
            if (store != null) {
                store.findById(id).value().ifPresent(d -> alive.add(new Copy(p, store, d)));
            }
        }
        if (alive.isEmpty()) {
            return null;
        }
        alive.sort(Comparator.comparingLong(Copy::version).reversed());
        return new Location(alive.get(0), List.copyOf(alive.subList(1, alive.size())), route.get().has(ROUTE_FROM));
    }

    // ================================================================== lectures

    @Override
    public Result<Optional<ObjectNode>> findById(String id) {
        long start = System.nanoTime();
        readLock.lock();
        try {
            ensureOpen();
            Result<Optional<ObjectNode>> route = routing.findById(id);
            List<String> read = new ArrayList<>();
            List<QueryStats> stats = new ArrayList<>();
            Optional<ObjectNode> found = Optional.empty();
            if (route.value().isPresent()) {
                for (String p : routePartitions(route.value().get())) {
                    FileDocumentStore store = partition(p, false);
                    if (store == null) {
                        continue;
                    }
                    Result<Optional<ObjectNode>> r = store.findById(id);
                    read.add(p);
                    stats.add(r.stats());
                    if (r.value().isPresent()) {
                        found = r.value();
                        break; // la partition principale a toujours la copie la plus récente
                    }
                }
            }
            return new Result<>(found, aggregate(read, stats, found.isPresent() ? 1 : 0, start, route.stats(),
                    List.of("index global _id → " + (read.isEmpty() ? "aucune partition" : String.join(", ", read)))));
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
            List<String> existing = existingPartitions();
            Set<String> targets = new LinkedHashSet<>(strategy.partitionsFor(f, new LinkedHashSet<>(existing)));
            targets.retainAll(existing);
            QueryStats routeStats = null;
            Optional<JsonNode> byId = idEquality(f);
            if (byId.isPresent() && !opts.forceCollscan()) {
                // filtre sur _id : l'index global dit quelle partition lire
                Result<Optional<ObjectNode>> route = routing.findById(byId.get().asText());
                routeStats = route.stats();
                targets.retainAll(route.value().map(PartitionedCollection::routePartitions).orElse(List.of()));
            }
            List<String> order = existing.stream().filter(targets::contains).toList();
            List<Result<List<ObjectNode>>> results = scatter(order, f, opts);

            Map<String, ObjectNode> merged = new LinkedHashMap<>();
            for (Result<List<ObjectNode>> r : results) {
                for (ObjectNode doc : r.value()) {
                    String id = doc.get(ID).asText();
                    ObjectNode seen = merged.get(id);
                    if (seen == null || seen.get(VERSION).asLong() < doc.get(VERSION).asLong()) {
                        merged.put(id, doc); // un déplacement interrompu peut laisser deux copies : la plus récente gagne
                    }
                }
            }
            List<ObjectNode> docs = merged.values().stream().limit(opts.limit() > 0 ? opts.limit() : Long.MAX_VALUE).toList();
            List<QueryStats> stats = results.stream().map(Result::stats).toList();
            List<String> considered = new ArrayList<>();
            for (int i = 0; i < order.size(); i++) {
                QueryStats s = stats.get(i);
                considered.add(order.get(i) + " : " + s.plan() + (s.index() != null ? " " + s.index() : "")
                        + " (" + s.docsExamined() + " docs examinés, " + s.returned() + " renvoyés)");
            }
            if (order.isEmpty()) {
                considered.add("aucune partition à lire");
            }
            return new Result<>(docs, aggregate(order, stats, docs.size(), start, routeStats, considered));
        } finally {
            readLock.unlock();
        }
    }

    /** Interroge les partitions : en parallèle (un thread virtuel par partition) s'il y en a plusieurs. */
    private List<Result<List<ObjectNode>>> scatter(List<String> names, Filter f, FindOptions opts) {
        List<FileDocumentStore> stores = names.stream().map(p -> partition(p, false)).toList();
        if (stores.size() == 1) {
            return List.of(stores.get(0).find(f, opts));
        }
        List<Callable<Result<List<ObjectNode>>>> tasks = stores.stream()
                .<Callable<Result<List<ObjectNode>>>>map(s -> () -> s.find(f, opts)).toList();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Result<List<ObjectNode>>> out = new ArrayList<>(tasks.size());
            for (Future<Result<List<ObjectNode>>> future : executor.invokeAll(tasks)) {
                out.add(future.get());
            }
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DocDbException("lecture interrompue", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new DocDbException("lecture d'une partition impossible", e.getCause());
        }
    }

    /** Additionne les statistiques des partitions lues (et de l'index global, compté comme lecture d'index). */
    private QueryStats aggregate(List<String> read, List<QueryStats> stats, long returned, long start,
                                 QueryStats route, List<String> considered) {
        Set<String> plans = new LinkedHashSet<>();
        Set<String> indexes = new LinkedHashSet<>();
        long keys = 0;
        long docs = 0;
        long bytes = 0;
        long indexBytes = 0;
        int files = 0;
        for (QueryStats s : stats) {
            plans.add(s.plan());
            if (s.index() != null) {
                indexes.add(s.index());
            }
            keys += s.keysExamined();
            docs += s.docsExamined();
            bytes += s.bytesRead();
            indexBytes += s.indexBytesRead();
            files += s.filesOpened();
        }
        if (route != null) {
            keys += route.keysExamined();
            bytes += route.bytesRead();
            indexBytes += route.bytesRead(); // l'index global, entrée et ligne {_id, p} comprises
            files += route.filesOpened();
            indexes.add("_id");
            plans.add(QueryStats.IXSCAN);
        }
        String plan = plans.size() == 1 ? plans.iterator().next() : plans.isEmpty() ? QueryStats.COLLSCAN : QueryStats.MIXED;
        String index = indexes.isEmpty() ? null : String.join(",", indexes);
        long micros = (System.nanoTime() - start) / 1_000;
        return new QueryStats(plan, index, returned, keys, docs, bytes, indexBytes, files, micros, considered,
                read, Math.max(1, existingPartitions().size()));
    }

    // ================================================================== état, index, maintenance

    @Override
    public CollectionStats stats() {
        readLock.lock();
        try {
            ensureOpen();
            long live = 0;
            long lines = 0;
            long dead = 0;
            long corrupt = 0;
            long size = 0;
            for (String p : existingPartitions()) {
                CollectionStats s = partition(p, false).stats();
                live += s.liveDocs();
                lines += s.totalLines();
                dead += s.deadLines();
                corrupt += s.corruptLines();
                size += s.fileSizeBytes();
            }
            return new CollectionStats(live, lines, dead, corrupt, size);
        } finally {
            readLock.unlock();
        }
    }

    /** Documents et taille de chaque partition : la répartition. */
    public List<PartitionInfo> partitionStats() {
        readLock.lock();
        try {
            ensureOpen();
            List<PartitionInfo> out = new ArrayList<>();
            for (String p : existingPartitions()) {
                CollectionStats s = partition(p, false).stats();
                out.add(new PartitionInfo(p, s.liveDocs(), s.fileSizeBytes()));
            }
            return out;
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public boolean createIndex(String field, boolean unique) {
        if (unique) {
            throw new IllegalArgumentException("index unique impossible sur une collection partitionnée : il ne serait "
                    + "vérifié que dans chaque partition (même règle que MongoDB, où un index unique doit contenir la clé "
                    + "de sharding) ; l'unicité de _id est assurée par l'index global");
        }
        writeLock.lock();
        try {
            ensureOpen();
            if (ID.equals(field) || indexFields.contains(field)) {
                return false;
            }
            IndexManager.validateField(field);
            for (String p : existingPartitions()) {
                partition(p, false).createIndex(field, false);
            }
            indexFields.add(field);
            writeMeta(dir, mapper, strategy, indexFields);
            return true;
        } catch (IOException e) {
            throw new DocDbException("écriture de " + META_FILE + " impossible", e);
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public boolean dropIndex(String field) {
        if (ID.equals(field)) {
            throw new IllegalArgumentException("l'index primaire _id ne peut pas être supprimé");
        }
        writeLock.lock();
        try {
            ensureOpen();
            if (!indexFields.remove(field)) {
                return false;
            }
            writeMeta(dir, mapper, strategy, indexFields);
            for (String p : existingPartitions()) {
                partition(p, false).dropIndex(field);
            }
            return true;
        } catch (IOException e) {
            throw new DocDbException("écriture de " + META_FILE + " impossible", e);
        } finally {
            writeLock.unlock();
        }
    }

    /** Les index, additionnés sur toutes les partitions. */
    @Override
    public List<IndexInfo> indexes() {
        readLock.lock();
        try {
            ensureOpen();
            Map<String, IndexInfo> byField = new LinkedHashMap<>();
            byField.put(ID, new IndexInfo(ID, true, false, 0, 0, 0));
            indexFields.forEach(f -> byField.put(f, new IndexInfo(f, false, false, 0, 0, 0)));
            for (String p : existingPartitions()) {
                for (IndexInfo i : partition(p, false).indexes()) {
                    byField.merge(i.field(), i, (a, b) -> new IndexInfo(a.field(), a.unique(), a.multikey() || b.multikey(),
                            a.fileEntries() + b.fileEntries(), a.logEntries() + b.logEntries(), a.fileBytes() + b.fileBytes()));
                }
            }
            return List.copyOf(byField.values());
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public void reindex() {
        forEachStore(DocumentStore::reindex);
    }

    @Override
    public void checkpoint() {
        forEachStore(DocumentStore::checkpoint);
    }

    @Override
    public CompactionReport compact() {
        long start = System.nanoTime();
        writeLock.lock();
        try {
            ensureOpen();
            long linesBefore = 0;
            long linesAfter = 0;
            long bytesBefore = 0;
            long bytesAfter = 0;
            for (String p : existingPartitions()) {
                CompactionReport r = partition(p, false).compact();
                linesBefore += r.linesBefore();
                linesAfter += r.linesAfter();
                bytesBefore += r.bytesBefore();
                bytesAfter += r.bytesAfter();
            }
            routing.compact();
            return new CompactionReport(linesBefore, linesAfter, bytesBefore, bytesAfter, (System.nanoTime() - start) / 1_000);
        } finally {
            writeLock.unlock();
        }
    }

    /** Les octets de l'index global comptent comme des octets d'index. */
    @Override
    public WriteStats writeStats() {
        readLock.lock();
        try {
            ensureOpen();
            long data = 0;
            long index = 0;
            for (FileDocumentStore store : partitions.values()) {
                WriteStats w = store.writeStats();
                data += w.dataBytes();
                index += w.indexBytes();
            }
            WriteStats r = routing.writeStats();
            return new WriteStats(data, index + r.dataBytes() + r.indexBytes());
        } finally {
            readLock.unlock();
        }
    }

    @Override
    public void close() {
        writeLock.lock();
        try {
            if (!closed) {
                closed = true;
                partitions.values().forEach(FileDocumentStore::close);
                partitions.clear();
                routing.close();
            }
        } finally {
            writeLock.unlock();
        }
    }

    // ================================================================== interne

    private interface StoreAction {
        void run(DocumentStore store);
    }

    private void forEachStore(StoreAction action) {
        writeLock.lock();
        try {
            ensureOpen();
            for (String p : existingPartitions()) {
                action.run(partition(p, false));
            }
            action.run(routing);
        } finally {
            writeLock.unlock();
        }
    }

    /** La partition {@code name}, ouverte à la demande ; {@code null} si elle n'existe pas et {@code create} est faux. */
    private FileDocumentStore partition(String partition, boolean create) {
        FileDocumentStore store = partitions.get(partition);
        if (store != null) {
            return store;
        }
        Path pdir = dir.resolve(partition);
        if (!create && !Files.isDirectory(pdir)) {
            return null;
        }
        return partitions.computeIfAbsent(partition, p -> {
            FileDocumentStore opened = FileDocumentStore.open(name + "/" + p, pdir, options, mapper);
            Set<String> existing = new HashSet<>();
            opened.indexes().forEach(i -> existing.add(i.field()));
            for (String field : indexFields) {
                if (!existing.contains(field)) {
                    opened.createIndex(field, false); // une partition créée après coup reçoit les index de la collection
                }
            }
            return opened;
        });
    }

    /** Les partitions qui existent sur le disque, dans l'ordre de la stratégie. */
    private List<String> existingPartitions() {
        Set<String> onDisk = new HashSet<>();
        try (Stream<Path> entries = Files.list(dir)) {
            entries.filter(Files::isDirectory).map(p -> p.getFileName().toString())
                    .filter(n -> !n.equals(ROUTING_DIR) && !n.startsWith(".")).forEach(onDisk::add);
        } catch (IOException e) {
            throw new DocDbException("lecture impossible de " + dir, e);
        }
        boolean hasNull = onDisk.remove(PartitionStrategy.NULL_PARTITION);
        List<String> ordered = new ArrayList<>();
        for (String p : strategy.declared()) {
            if (onDisk.remove(p)) {
                ordered.add(p);
            }
        }
        onDisk.stream().sorted().forEach(ordered::add); // stratégie par valeur : partitions découvertes sur le disque
        if (hasNull) {
            ordered.add(PartitionStrategy.NULL_PARTITION);
        }
        return ordered;
    }

    private String partitionOf(ObjectNode doc) {
        return strategy.partitionFor(Filter.valueAt(doc, strategy.key()));
    }

    /** Copie du document avec un {@code _id} (UUID s'il manque). */
    private static ObjectNode withId(ObjectNode doc) {
        if (doc == null) {
            throw new IllegalArgumentException("document obligatoire");
        }
        ObjectNode copy = doc.deepCopy();
        JsonNode raw = copy.get(ID);
        if (raw == null || raw.isNull()) {
            copy.put(ID, UUID.randomUUID().toString());
        } else if (!(raw.isTextual() || raw.isNumber()) || raw.asText().isEmpty()) {
            throw new IllegalArgumentException("_id doit être une chaîne ou un nombre non vide");
        }
        return copy;
    }

    private ObjectNode route(String id, String partition, String from) {
        ObjectNode route = mapper.createObjectNode().put(ID, id).put(ROUTE_PARTITION, partition);
        if (from != null) {
            route.put(ROUTE_FROM, from);
        }
        return route;
    }

    /** La partition principale d'une entrée de l'index global, puis celle d'un déplacement en cours. */
    private static List<String> routePartitions(ObjectNode route) {
        List<String> out = new ArrayList<>(2);
        out.add(route.path(ROUTE_PARTITION).asText());
        if (route.has(ROUTE_FROM) && !route.get(ROUTE_FROM).asText().equals(out.get(0))) {
            out.add(route.get(ROUTE_FROM).asText());
        }
        return out;
    }

    /** La valeur d'une condition d'égalité sur {@code _id}, si le filtre en a une. */
    private static Optional<JsonNode> idEquality(Filter f) {
        return f.conditions().stream()
                .filter(c -> c.path().equals(ID) && c.op() == Filter.Op.EQ)
                .map(Filter.Condition::operand)
                .filter(v -> v.isTextual() || v.isNumber())
                .findFirst();
    }

    private static void writeMeta(Path dir, ObjectMapper mapper, PartitionStrategy strategy, List<String> fields)
            throws IOException {
        ObjectNode root = mapper.createObjectNode();
        root.put("version", 1);
        root.set("partitioning", strategy.toJson(mapper));
        ArrayNode indexes = root.putArray("indexes");
        fields.forEach(f -> indexes.addObject().put("field", f).put("unique", false));
        Path tmp = dir.resolve(META_FILE + ".tmp");
        Files.write(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(root));
        Files.move(tmp, dir.resolve(META_FILE), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private void ensureOpen() {
        if (closed) {
            throw new DocDbException("collection fermée : " + name);
        }
    }
}
