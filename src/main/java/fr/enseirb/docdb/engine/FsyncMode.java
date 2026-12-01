package fr.enseirb.docdb.engine;

import java.util.Locale;

/**
 * Quand forcer l'écriture physique sur le disque ({@code FileChannel.force}).
 * <ul>
 *   <li>{@link #ALWAYS} : chaque opération d'écriture est sur le disque quand la méthode rend la main.</li>
 *   <li>{@link #BATCH} : un {@code force()} toutes les {@code batchSize} lignes et à la fermeture. Un crash du
 *       processus ne perd rien (les données sont déjà dans le noyau), mais un crash de la machine peut perdre
 *       le dernier lot.</li>
 * </ul>
 * Dans les deux modes, {@code insertMany} fait un seul {@code force()} par lot.
 */
public enum FsyncMode {
    ALWAYS, BATCH;

    public static FsyncMode parse(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "always" -> ALWAYS;
            case "batch" -> BATCH;
            default -> throw new IllegalArgumentException("fsync inconnu : " + value + " (attendu : always|batch)");
        };
    }
}
