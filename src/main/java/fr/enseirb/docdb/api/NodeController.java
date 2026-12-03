package fr.enseirb.docdb.api;

import fr.enseirb.docdb.engine.Database;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

/**
 * Qui est ce nœud, et quel est l'état du cluster.
 * <p>
 * Pour l'instant la base tourne sur un seul nœud ({@code standalone}). Ces deux routes sont le point d'extension des
 * étapes suivantes : la réplication (étape 5) remplira le rôle (leader / follower), les pairs, le dernier LSN appliqué
 * et le write concern ; Kubernetes (étape 6) donnera un {@code NODE_ID} par pod. L'interface les affiche déjà.
 */
@RestController
public class NodeController {

    /** Ce que ce nœud sait faire ; l'interface n'affiche que les écrans correspondants. */
    static final List<String> FEATURES = List.of("crud", "indexes", "explain", "partitioning", "import");

    private final Database db;
    private final String nodeId;
    private final String fsync;
    private final long startedAt = System.currentTimeMillis();

    public NodeController(Database db, @Value("${docdb.node-id:}") String nodeId, @Value("${docdb.fsync:always}") String fsync) {
        this.db = db;
        this.nodeId = nodeId == null || nodeId.isBlank() ? hostname() : nodeId;
        this.fsync = fsync;
    }

    @GetMapping("/node")
    public ApiModels.NodeInfo node() {
        String version = NodeController.class.getPackage().getImplementationVersion();
        return new ApiModels.NodeInfo(nodeId, version == null ? "dev" : version, db.dataDir().toAbsolutePath().toString(),
                fsync, startedAt, System.currentTimeMillis() - startedAt, "standalone", FEATURES);
    }

    @GetMapping("/cluster")
    public ApiModels.ClusterInfo cluster(HttpServletRequest request) {
        String url = request.getScheme() + "://" + request.getServerName() + ":" + request.getServerPort();
        ApiModels.NodeStatus self = new ApiModels.NodeStatus(nodeId, url, "standalone", "UP", true, null);
        return new ApiModels.ClusterInfo("standalone", nodeId, null, List.of(self));
    }

    private static String hostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "docdb";
        }
    }
}
