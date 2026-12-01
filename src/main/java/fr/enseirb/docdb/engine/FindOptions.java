package fr.enseirb.docdb.engine;

/**
 * Options d'une recherche.
 *
 * @param limit nombre maximum de documents renvoyés ({@code <= 0} = pas de limite)
 * @param hint  {@code null} = le planificateur choisit ; {@link #COLLSCAN} = forcer le parcours complet ;
 *              un nom de champ = forcer cet index (comme {@code hint()} de MongoDB)
 */
public record FindOptions(int limit, String hint) {

    /** Valeur de {@code hint} qui force un COLLSCAN (MongoDB : {@code hint({$natural: 1})}). */
    public static final String COLLSCAN = "$natural";

    public static FindOptions limit(int limit) {
        return new FindOptions(limit, null);
    }

    public static FindOptions collscan(int limit) {
        return new FindOptions(limit, COLLSCAN);
    }

    public static FindOptions hint(String field, int limit) {
        return new FindOptions(limit, field);
    }

    public boolean forceCollscan() {
        return COLLSCAN.equals(hint);
    }
}
