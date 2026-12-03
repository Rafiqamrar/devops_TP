package fr.enseirb.docdb.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.engine.Database;
import fr.enseirb.docdb.engine.DocumentStore;
import fr.enseirb.docdb.engine.Filter;
import fr.enseirb.docdb.engine.FindOptions;
import fr.enseirb.docdb.engine.Result;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * L'API publique des documents (le contrat de la spec) :
 * <pre>
 * POST   /collections/{c}/docs            insérer un document, ou un tableau (insertMany) → 201
 * GET    /collections/{c}/docs?limit&skip parcourir les documents
 * GET    /collections/{c}/docs/{id}       lire par _id (?explain=true : avec les statistiques)
 * PUT    /collections/{c}/docs/{id}       remplacer
 * PATCH  /collections/{c}/docs/{id}       modifier certains champs ($set)
 * DELETE /collections/{c}/docs/{id}       supprimer
 * POST   /collections/{c}/find            {"filter":…, "limit":…, "skip":…, "hint":…, "collscan":…} (?explain=true)
 * </pre>
 * Un insert dans une collection inconnue la crée, comme MongoDB ; une lecture répond 404.
 */
@RestController
@RequestMapping("/collections/{collection}")
public class DocumentController {

    /** Limite appliquée quand la requête n'en donne pas (0 = pas de limite, à demander explicitement). */
    static final int DEFAULT_LIMIT = 100;

    private final Database db;
    private final ObjectMapper mapper;

    public DocumentController(Database db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    @PostMapping("/docs")
    public ResponseEntity<ObjectNode> insert(@PathVariable String collection, @RequestBody JsonNode body) {
        DocumentStore store = db.collection(collection);
        ObjectNode response = mapper.createObjectNode();
        if (body instanceof ObjectNode doc) {
            response.put("_id", store.insert(doc));
        } else if (body != null && body.isArray()) {
            List<ObjectNode> docs = new ArrayList<>(body.size());
            for (JsonNode d : body) {
                if (!(d instanceof ObjectNode o)) {
                    throw new IllegalArgumentException("un tableau d'objets JSON est attendu");
                }
                docs.add(o);
            }
            List<String> ids = store.insertMany(docs);
            response.put("count", ids.size());
            response.set("ids", mapper.valueToTree(ids));
        } else {
            throw new IllegalArgumentException("un objet JSON ou un tableau d'objets est attendu");
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @GetMapping("/docs")
    public ResponseEntity<?> list(@PathVariable String collection,
                                  @RequestParam(defaultValue = "50") int limit,
                                  @RequestParam(defaultValue = "0") int skip) {
        return find(collection, new ApiModels.FindRequest(null, limit, skip, null, null), false);
    }

    @GetMapping("/docs/{id}")
    public ResponseEntity<?> get(@PathVariable String collection, @PathVariable String id,
                                 @RequestParam(defaultValue = "false") boolean explain) {
        Result<Optional<ObjectNode>> result = existing(collection).findById(id);
        if (explain) {
            return ResponseEntity.ok(new ApiModels.DocumentResponse(result.value().orElse(null), result.stats()));
        }
        return ResponseEntity.ok(result.value().orElseThrow(() -> notFound(collection, id)));
    }

    @PutMapping("/docs/{id}")
    public ObjectNode replace(@PathVariable String collection, @PathVariable String id, @RequestBody ObjectNode doc) {
        if (!existing(collection).replace(id, doc)) {
            throw notFound(collection, id);
        }
        return mapper.createObjectNode().put("_id", id).put("replaced", true);
    }

    @PatchMapping("/docs/{id}")
    public ObjectNode update(@PathVariable String collection, @PathVariable String id, @RequestBody ObjectNode patch) {
        if (!existing(collection).update(id, patch)) {
            throw notFound(collection, id);
        }
        return mapper.createObjectNode().put("_id", id).put("updated", true);
    }

    @DeleteMapping("/docs/{id}")
    public ObjectNode delete(@PathVariable String collection, @PathVariable String id) {
        if (!existing(collection).delete(id)) {
            throw notFound(collection, id);
        }
        return mapper.createObjectNode().put("_id", id).put("deleted", true);
    }

    /**
     * La recherche. Le moteur ne connaît que {@code limit} : {@code skip} est appliqué ici, en demandant
     * {@code skip + limit + 1} documents (le +1 dit s'il y a une page suivante).
     */
    @PostMapping("/find")
    public ResponseEntity<?> find(@PathVariable String collection,
                                  @RequestBody(required = false) ApiModels.FindRequest request,
                                  @RequestParam(defaultValue = "false") boolean explain) {
        ApiModels.FindRequest req = request == null ? new ApiModels.FindRequest(null, null, null, null, null) : request;
        // explain montre la requête telle qu'elle est posée : sans limite par défaut, sans le document « +1 » de la pagination
        int limit = req.limit() != null ? req.limit() : explain ? 0 : DEFAULT_LIMIT;
        int skip = req.skip() == null ? 0 : req.skip();
        if (limit < 0 || skip < 0) {
            throw new IllegalArgumentException("limit et skip doivent être positifs");
        }
        int fetch = limit == 0 ? 0 : skip + limit + (explain ? 0 : 1);
        FindOptions options;
        if (Boolean.TRUE.equals(req.collscan())) {
            options = FindOptions.collscan(fetch);
        } else if (req.hint() != null && !req.hint().isBlank()) {
            options = FindOptions.hint(req.hint(), fetch);
        } else {
            options = FindOptions.limit(fetch);
        }
        Result<List<ObjectNode>> result = existing(collection).find(Filter.of(req.filter()), options);
        if (explain) {
            ObjectNode body = mapper.createObjectNode();
            body.set("stats", mapper.valueToTree(result.stats()));
            return ResponseEntity.ok(body);
        }
        List<ObjectNode> docs = result.value();
        boolean hasMore = limit > 0 && docs.size() > skip + limit;
        int to = limit == 0 ? docs.size() : Math.min(docs.size(), skip + limit);
        List<ObjectNode> page = docs.subList(Math.min(skip, to), to);
        return ResponseEntity.ok(new ApiModels.FindResponse(page, result.stats(), skip, limit, hasMore));
    }

    private DocumentStore existing(String collection) {
        if (!db.exists(collection)) {
            throw new ApiExceptionHandler.NotFoundException("collection inconnue : " + collection);
        }
        return db.collection(collection);
    }

    private static ApiExceptionHandler.NotFoundException notFound(String collection, String id) {
        return new ApiExceptionHandler.NotFoundException("document " + id + " absent de " + collection);
    }
}
