package fr.enseirb.docdb.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fr.enseirb.docdb.engine.CollectionStats;
import fr.enseirb.docdb.engine.IndexInfo;
import fr.enseirb.docdb.engine.QueryStats;
import fr.enseirb.docdb.engine.partition.PartitionInfo;

import java.util.List;

/** Les corps JSON de l'API REST (requêtes et réponses). */
public final class ApiModels {

    private ApiModels() {
    }

    /** {@code POST /collections} : une collection simple, ou partitionnée si {@code partitioning} est présent. */
    public record CreateCollectionRequest(String name, PartitioningRequest partitioning) {
    }

    /** Stratégie de partitionnement : {@code hash} (key, partitions), {@code range} (key, bounds) ou {@code value} (key). */
    public record PartitioningRequest(String strategy, String key, Integer partitions, List<JsonNode> bounds) {
    }

    /** {@code POST /collections/{c}/find} : {@code {"filter":{"OwnerUserId":41}, "limit":10}}. */
    public record FindRequest(JsonNode filter, Integer limit, Integer skip, String hint, Boolean collscan) {
    }

    public record FindResponse(List<ObjectNode> docs, QueryStats stats, int skip, int limit, boolean hasMore) {
    }

    public record DocumentResponse(ObjectNode doc, QueryStats stats) {
    }

    public record IndexRequest(String field, Boolean unique) {
    }

    /** Une collection dans la liste : son nom et son partitionnement. */
    public record CollectionSummary(String name, boolean partitioned, String strategy, JsonNode partitioning) {
    }

    /** {@code GET /collections/{c}/stats} : tout ce qu'on sait d'une collection. */
    public record CollectionDetails(String name, boolean partitioned, String strategy, JsonNode partitioning,
                                    CollectionStats stats, List<IndexInfo> indexes, List<PartitionInfo> partitions) {
    }

    public record ImportReport(String file, long rows, long micros, long dataBytes, long indexBytes) {
    }

    /**
     * {@code GET /node} : qui suis-je. {@code features} dit ce que ce nœud sait faire : l'interface n'affiche que les
     * écrans correspondants (réplication et sharding arriveront aux étapes suivantes).
     */
    public record NodeInfo(String nodeId, String version, String dataDir, String fsync, long startedAt, long uptimeMs,
                           String role, List<String> features) {
    }

    /** Un nœud du cluster, vu par celui qui répond. */
    public record NodeStatus(String id, String url, String role, String status, boolean self, Long lastLsn) {
    }

    /**
     * {@code GET /cluster} : {@code standalone} tant qu'il n'y a pas de réplication (un seul nœud). Aux étapes 5 et 6 :
     * {@code replicated}, le leader, le write concern et l'état de chaque pod.
     */
    public record ClusterInfo(String mode, String leader, String writeConcern, List<NodeStatus> nodes) {
    }

    public record ApiError(int status, String error, String message) {
    }
}
