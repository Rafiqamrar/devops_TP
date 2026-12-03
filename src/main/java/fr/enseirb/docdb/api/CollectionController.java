package fr.enseirb.docdb.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.bench.JsonLoader;
import fr.enseirb.docdb.bench.PostsXmlLoader;
import fr.enseirb.docdb.engine.CompactionReport;
import fr.enseirb.docdb.engine.Database;
import fr.enseirb.docdb.engine.DocumentStore;
import fr.enseirb.docdb.engine.IndexInfo;
import fr.enseirb.docdb.engine.StoreOptions;
import fr.enseirb.docdb.engine.WriteStats;
import fr.enseirb.docdb.engine.partition.HashStrategy;
import fr.enseirb.docdb.engine.partition.PartitionInfo;
import fr.enseirb.docdb.engine.partition.PartitionStrategy;
import fr.enseirb.docdb.engine.partition.PartitionedCollection;
import fr.enseirb.docdb.engine.partition.RangeStrategy;
import fr.enseirb.docdb.engine.partition.ValueStrategy;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * L'administration des collections :
 * <pre>
 * GET    /collections                       la liste
 * POST   /collections                       en créer une (simple, ou partitionnée avec "partitioning") → 201
 * GET    /collections/{c}                   détails : statistiques, index, partitions (aussi /stats, route de la spec)
 * DELETE /collections/{c}                   la supprimer avec tous ses fichiers
 * GET    /collections/{c}/indexes           les index
 * POST   /collections/{c}/indexes           {"field":"OwnerUserId","unique":false} → 201 (200 s'il existait)
 * DELETE /collections/{c}/indexes/{field}   supprimer un index
 * GET    /collections/{c}/partitions        répartition des documents (collection partitionnée)
 * POST   /collections/{c}/compact           compaction
 * POST   /collections/{c}/reindex           reconstruction des index
 * POST   /collections/{c}/import            fichier (multipart "file") : .json, .jsonl ou Posts.xml
 * </pre>
 */
@RestController
@RequestMapping("/collections")
public class CollectionController {

    private final Database db;
    private final ObjectMapper mapper;

    public CollectionController(Database db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    @GetMapping
    public List<ApiModels.CollectionSummary> list() {
        return db.collectionNames().stream().map(name -> summary(name, db.collection(name))).toList();
    }

    @PostMapping
    public ResponseEntity<ApiModels.CollectionSummary> create(@RequestBody ApiModels.CreateCollectionRequest request) {
        if (request == null || request.name() == null || request.name().isBlank()) {
            throw new IllegalArgumentException("nom de collection obligatoire");
        }
        String name = request.name().strip();
        if (db.exists(name)) {
            throw new ConflictException("la collection " + name + " existe déjà");
        }
        DocumentStore store = request.partitioning() == null
                ? db.collection(name)
                : db.createPartitioned(name, strategy(request.partitioning()));
        return ResponseEntity.status(HttpStatus.CREATED).body(summary(name, store));
    }

    @GetMapping({"/{collection}", "/{collection}/stats"})
    public ApiModels.CollectionDetails details(@PathVariable String collection) {
        DocumentStore store = existing(collection);
        List<PartitionInfo> partitions = store instanceof PartitionedCollection p ? p.partitionStats() : List.of();
        ApiModels.CollectionSummary s = summary(collection, store);
        return new ApiModels.CollectionDetails(collection, s.partitioned(), s.strategy(), s.partitioning(),
                store.stats(), store.indexes(), partitions);
    }

    @DeleteMapping("/{collection}")
    public ObjectNode drop(@PathVariable String collection) {
        if (!db.drop(collection)) {
            throw new ApiExceptionHandler.NotFoundException("collection inconnue : " + collection);
        }
        return mapper.createObjectNode().put("name", collection).put("dropped", true);
    }

    @GetMapping("/{collection}/indexes")
    public List<IndexInfo> indexes(@PathVariable String collection) {
        return existing(collection).indexes();
    }

    @PostMapping("/{collection}/indexes")
    public ResponseEntity<ObjectNode> createIndex(@PathVariable String collection, @RequestBody ApiModels.IndexRequest request) {
        if (request == null || request.field() == null || request.field().isBlank()) {
            throw new IllegalArgumentException("champ obligatoire : {\"field\": \"…\"}");
        }
        boolean unique = Boolean.TRUE.equals(request.unique());
        boolean created = existing(collection).createIndex(request.field().strip(), unique);
        ObjectNode body = mapper.createObjectNode().put("field", request.field().strip()).put("unique", unique).put("created", created);
        return ResponseEntity.status(created ? HttpStatus.CREATED : HttpStatus.OK).body(body);
    }

    @DeleteMapping("/{collection}/indexes/{field}")
    public ObjectNode dropIndex(@PathVariable String collection, @PathVariable String field) {
        if (!existing(collection).dropIndex(field)) {
            throw new ApiExceptionHandler.NotFoundException("aucun index sur " + field);
        }
        return mapper.createObjectNode().put("field", field).put("dropped", true);
    }

    @GetMapping("/{collection}/partitions")
    public List<PartitionInfo> partitions(@PathVariable String collection) {
        if (!(existing(collection) instanceof PartitionedCollection partitioned)) {
            throw new IllegalArgumentException("la collection " + collection + " n'est pas partitionnée");
        }
        return partitioned.partitionStats();
    }

    @PostMapping("/{collection}/compact")
    public CompactionReport compact(@PathVariable String collection) {
        return existing(collection).compact();
    }

    @PostMapping("/{collection}/reindex")
    public List<IndexInfo> reindex(@PathVariable String collection) {
        DocumentStore store = existing(collection);
        store.reindex();
        return store.indexes();
    }

    /** Importe un fichier dans la collection (créée si besoin) : JSON (tableau ou JSON Lines) ou Posts.xml. */
    @PostMapping("/{collection}/import")
    public ApiModels.ImportReport importFile(@PathVariable String collection, @RequestParam("file") MultipartFile file)
            throws IOException {
        String name = file.getOriginalFilename() == null ? "upload" : file.getOriginalFilename();
        String lower = name.toLowerCase(Locale.ROOT);
        boolean json = lower.endsWith(".json") || lower.endsWith(".jsonl") || lower.endsWith(".ndjson");
        if (!json && !lower.endsWith(".xml")) {
            throw new IllegalArgumentException("format non reconnu : " + name + " (.json, .jsonl, .ndjson ou .xml)");
        }
        DocumentStore store = db.collection(collection);
        Path tmp = Files.createTempFile("docdb-import-", json ? ".json" : ".xml");
        try {
            file.transferTo(tmp);
            WriteStats before = store.writeStats();
            PostsXmlLoader.LoadReport report = json
                    ? JsonLoader.load(store, tmp, StoreOptions.DEFAULT_BATCH_SIZE, s -> { })
                    : PostsXmlLoader.load(store, tmp, StoreOptions.DEFAULT_BATCH_SIZE, s -> { });
            store.checkpoint();
            WriteStats after = store.writeStats();
            return new ApiModels.ImportReport(name, report.rows(), report.micros(),
                    after.dataBytes() - before.dataBytes(), after.indexBytes() - before.indexBytes());
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    // ------------------------------------------------------------------ interne

    /** Une collection qui existe déjà : 404 sinon (on ne la crée pas en la lisant). */
    private DocumentStore existing(String collection) {
        if (!db.exists(collection)) {
            throw new ApiExceptionHandler.NotFoundException("collection inconnue : " + collection);
        }
        return db.collection(collection);
    }

    private ApiModels.CollectionSummary summary(String name, DocumentStore store) {
        if (store instanceof PartitionedCollection p) {
            return new ApiModels.CollectionSummary(name, true, p.strategy().describe(), p.strategy().toJson(mapper));
        }
        return new ApiModels.CollectionSummary(name, false, null, null);
    }

    private static PartitionStrategy strategy(ApiModels.PartitioningRequest p) {
        String strategy = p.strategy() == null ? "hash" : p.strategy();
        return switch (strategy) {
            case "hash" -> new HashStrategy(p.key(), p.partitions() == null ? 8 : p.partitions());
            case "range" -> {
                if (p.bounds() == null || p.bounds().isEmpty()) {
                    throw new IllegalArgumentException("une stratégie par plage a besoin de bornes (\"bounds\")");
                }
                yield new RangeStrategy(p.key(), List.<JsonNode>copyOf(p.bounds()));
            }
            case "value" -> new ValueStrategy(p.key());
            default -> throw new IllegalArgumentException("stratégie inconnue : " + strategy + " (hash, range ou value)");
        };
    }

    /** Ressource déjà existante : 409. */
    public static final class ConflictException extends RuntimeException {
        public ConflictException(String message) {
            super(message);
        }
    }
}
