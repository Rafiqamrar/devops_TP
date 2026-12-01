package fr.enseirb.docdb.engine;

import java.util.List;
import java.util.Locale;

/**
 * Ce qu'une lecture a coûté : c'est l'équivalent de {@code explain("executionStats")} de MongoDB.
 *
 * @param plan           {@code COLLSCAN} (tout le fichier) ou {@code IXSCAN} (par un index)
 * @param index          index utilisé, {@code null} pour un COLLSCAN
 * @param returned       nombre de documents renvoyés
 * @param keysExamined   entrées d'index lues (0 pour un COLLSCAN)
 * @param docsExamined   lignes de {@code data.jsonl} examinées (vérification du CRC puis parsing JSON)
 * @param bytesRead      octets réellement lus sur le disque, index et données compris
 * @param indexBytesRead dont octets lus dans les fichiers d'index (planification comprise)
 * @param filesOpened    fichiers lus pour répondre
 * @param micros         durée totale de la requête, en microsecondes ({@link System#nanoTime()})
 * @param considered     plans envisagés par le planificateur, avec leur coût estimé
 * @param partitions     partitions lues (collection partitionnée), vide sinon
 * @param partitionsTotal nombre de partitions de la collection, 0 si elle n'est pas partitionnée
 */
public record QueryStats(String plan, String index, long returned, long keysExamined, long docsExamined,
                         long bytesRead, long indexBytesRead, int filesOpened, long micros, List<String> considered,
                         List<String> partitions, int partitionsTotal) {

    public static final String COLLSCAN = "COLLSCAN";
    public static final String IXSCAN = "IXSCAN";
    /** Collection partitionnée dont les partitions n'ont pas toutes choisi le même plan. */
    public static final String MIXED = "MIXED";

    public QueryStats {
        considered = considered == null ? List.of() : List.copyOf(considered);
        partitions = partitions == null ? List.of() : List.copyOf(partitions);
    }

    /** Statistiques d'une collection non partitionnée. */
    public QueryStats(String plan, String index, long returned, long keysExamined, long docsExamined,
                      long bytesRead, long indexBytesRead, int filesOpened, long micros, List<String> considered) {
        this(plan, index, returned, keysExamined, docsExamined, bytesRead, indexBytesRead, filesOpened, micros,
                considered, List.of(), 0);
    }

    /** Statistiques d'un COLLSCAN, sans planification (format de l'étape 1). */
    public QueryStats(String plan, long returned, long bytesRead, long docsExamined, int filesOpened, long micros) {
        this(plan, null, returned, 0, docsExamined, bytesRead, 0, filesOpened, micros, List.of());
    }

    public double millis() {
        return micros / 1000.0;
    }

    /**
     * Ligne affichée par la CLI.
     * <ul>
     *   <li>COLLSCAN : {@code [COLLSCAN] returned=… bytesRead=… docsExamined=… filesOpened=… time=…ms} (inchangé depuis l'étape 1)</li>
     *   <li>IXSCAN : {@code [IXSCAN] index=… returned=… bytesRead=… docsExamined=… filesOpened=… keysExamined=… time=…ms}</li>
     *   <li>collection partitionnée : {@code partitions=lues/total} juste après le plan</li>
     * </ul>
     */
    public String format() {
        String parts = partitionsTotal > 0 ? " partitions=" + partitions.size() + "/" + partitionsTotal : "";
        if (index == null) {
            return String.format(Locale.ROOT, "[%s]%s returned=%d bytesRead=%d docsExamined=%d filesOpened=%d time=%.3fms",
                    plan, parts, returned, bytesRead, docsExamined, filesOpened, millis());
        }
        return String.format(Locale.ROOT,
                "[%s] index=%s%s returned=%d bytesRead=%d docsExamined=%d filesOpened=%d keysExamined=%d time=%.3fms",
                plan, index, parts, returned, bytesRead, docsExamined, filesOpened, keysExamined, millis());
    }
}
