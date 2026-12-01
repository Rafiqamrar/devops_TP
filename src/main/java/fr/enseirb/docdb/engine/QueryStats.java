package fr.enseirb.docdb.engine;

import java.util.Locale;

/**
 * Ce qu'une lecture a coûté. C'est la mesure de référence des étapes suivantes (index, partitionnement).
 *
 * @param plan         stratégie d'exécution ({@code COLLSCAN} tant qu'il n'y a pas d'index)
 * @param returned     nombre de documents renvoyés
 * @param bytesRead    octets réellement lus sur le disque (compteur posé sur le flux du fichier)
 * @param docsExamined lignes du journal examinées (vérification du CRC puis parsing JSON)
 * @param filesOpened  fichiers ouverts pour répondre
 * @param micros       durée totale de la requête, en microsecondes ({@link System#nanoTime()})
 */
public record QueryStats(String plan, long returned, long bytesRead, long docsExamined, int filesOpened, long micros) {

    public static final String COLLSCAN = "COLLSCAN";

    /** Ligne affichée par la CLI : {@code [COLLSCAN] returned=… bytesRead=… docsExamined=… filesOpened=… time=…ms}. */
    public String format() {
        return String.format(Locale.ROOT, "[%s] returned=%d bytesRead=%d docsExamined=%d filesOpened=%d time=%.3fms",
                plan, returned, bytesRead, docsExamined, filesOpened, micros / 1000.0);
    }
}
