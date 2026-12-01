package fr.enseirb.docdb.engine.query;

import com.fasterxml.jackson.databind.JsonNode;
import fr.enseirb.docdb.engine.Filter;
import fr.enseirb.docdb.engine.FindOptions;
import fr.enseirb.docdb.engine.index.Index;
import fr.enseirb.docdb.engine.index.IndexEntry;
import fr.enseirb.docdb.engine.index.IndexKey;
import fr.enseirb.docdb.engine.index.IndexManager;
import fr.enseirb.docdb.engine.index.IoStats;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Le planificateur : choisit entre un COLLSCAN et un IXSCAN, comme celui de MongoDB.
 * <ol>
 *   <li>Pour chaque champ du filtre qui a un index, il traduit les conditions en plages de clés : égalité → une clé,
 *       {@code $in} → plusieurs clés, {@code $gt/$gte/$lt/$lte} → une plage. Les conditions sur un même champ sont
 *       intersectées ({@code Score >= 10} et {@code < 20} → {@code [10, 20]}), sauf sur un index <em>multikey</em> :
 *       deux conditions peuvent y être vraies sur deux éléments différents du tableau.</li>
 *   <li>Il estime le nombre de clés par deux dichotomies par plage : c'est sa statistique de cardinalité.</li>
 *   <li>Il compare les coûts, en octets : IXSCAN ≈ clés × 32 o + documents × 2 × taille moyenne d'un document
 *       (une lecture par offset, aléatoire, coûte plus qu'une lecture séquentielle) ; COLLSCAN = taille de
 *       {@code data.jsonl}. Le moins cher gagne : au-delà d'environ la moitié de la collection, un index n'est
 *       plus utilisé.</li>
 * </ol>
 * {@code $ne} et les égalités sur un objet ou un tableau ne peuvent pas utiliser d'index. Le filtre complet est
 * toujours réévalué sur chaque document lu.
 */
public final class QueryPlanner {

    public enum Kind { COLLSCAN, IXSCAN }

    /** Une lecture par offset est comptée comme deux fois la taille du document lu. */
    static final int RANDOM_READ_FACTOR = 2;

    /**
     * @param kind          stratégie retenue
     * @param index         index utilisé (IXSCAN)
     * @param bounds        plages à lire dans l'index (IXSCAN)
     * @param estimatedKeys clés estimées dans ces plages
     * @param considered    les plans envisagés et leur coût, pour {@code explain}
     */
    public record Plan(Kind kind, Index index, List<Index.Bounds> bounds, long estimatedKeys, List<String> considered) {
    }

    private record Candidate(Index index, List<Index.Bounds> bounds, long keys, long cost) {
    }

    private QueryPlanner() {
    }

    public static Plan plan(Filter filter, IndexManager indexes, FindOptions options, long dataSize, IoStats io)
            throws IOException {
        if (options.forceCollscan()) {
            return collscan(List.of("COLLSCAN forcé"));
        }
        Map<String, List<Filter.Condition>> byField = new LinkedHashMap<>();
        for (Filter.Condition c : filter.conditions()) {
            byField.computeIfAbsent(c.path(), p -> new ArrayList<>()).add(c);
        }
        String hint = options.hint();
        if (hint != null && indexes.indexFor(hint).isEmpty()) {
            throw new IllegalArgumentException("aucun index sur le champ '" + hint + "'");
        }

        long avgDoc = Math.max(1, dataSize / Math.max(1, indexes.approxDocs()));
        List<Candidate> candidates = new ArrayList<>();
        for (Map.Entry<String, List<Filter.Condition>> field : byField.entrySet()) {
            Optional<Index> index = indexes.indexFor(field.getKey());
            if (index.isEmpty() || (hint != null && !hint.equals(field.getKey()))) {
                continue;
            }
            for (List<Index.Range> ranges : rangeOptions(field.getValue(), index.get().multikey())) {
                List<Index.Bounds> bounds = new ArrayList<>();
                long keys = index.get().estimate(ranges, io, bounds);
                long docs = options.limit() > 0 ? Math.min(keys, options.limit()) : keys;
                long cost = keys * IndexEntry.SIZE + docs * RANDOM_READ_FACTOR * avgDoc;
                candidates.add(new Candidate(index.get(), bounds, keys, cost));
            }
        }
        if (hint != null && candidates.isEmpty()) {
            throw new IllegalArgumentException("l'index '" + hint + "' ne peut pas servir ce filtre");
        }

        List<String> considered = new ArrayList<>();
        for (Candidate c : candidates) {
            considered.add(String.format(Locale.ROOT, "IXSCAN %s : ≈ %d clés, coût ≈ %d o", c.index().field(), c.keys(), c.cost()));
        }
        considered.add(String.format(Locale.ROOT, "COLLSCAN : coût = %d o", dataSize));
        Optional<Candidate> best = candidates.stream().min(Comparator.comparingLong(Candidate::cost));
        if (best.isEmpty() || (hint == null && best.get().cost() >= dataSize)) {
            return collscan(considered);
        }
        Candidate c = best.get();
        return new Plan(Kind.IXSCAN, c.index(), c.bounds(), c.keys(), considered);
    }

    private static Plan collscan(List<String> considered) {
        return new Plan(Kind.COLLSCAN, null, List.of(), 0, considered);
    }

    /**
     * Les jeux de plages possibles pour les conditions d'un champ : un seul jeu (l'intersection) pour un index
     * classique, un jeu par condition pour un index multikey.
     */
    static List<List<Index.Range>> rangeOptions(List<Filter.Condition> conditions, boolean multikey) {
        List<List<Index.Range>> perCondition = new ArrayList<>();
        for (Filter.Condition c : conditions) {
            List<Index.Range> ranges = ranges(c);
            if (ranges != null) {
                perCondition.add(ranges);
            }
        }
        if (perCondition.isEmpty()) {
            return List.of();
        }
        if (multikey) {
            return perCondition;
        }
        List<Index.Range> intersection = perCondition.get(0);
        for (int i = 1; i < perCondition.size(); i++) {
            intersection = intersect(intersection, perCondition.get(i));
        }
        return List.of(intersection);
    }

    /** Les plages de clés d'une condition, ou {@code null} si elle ne peut pas utiliser d'index. */
    static List<Index.Range> ranges(Filter.Condition c) {
        JsonNode operand = c.operand();
        return switch (c.op()) {
            case EQ -> {
                IndexKey.Key key = IndexKey.of(operand);
                yield key == null ? null : List.of(new Index.Range(key.bytes(), key.bytes()));
            }
            case IN -> {
                List<Index.Range> points = new ArrayList<>();
                for (JsonNode value : operand) {
                    IndexKey.Key key = IndexKey.of(value);
                    if (key == null) {
                        yield null;
                    }
                    points.add(new Index.Range(key.bytes(), key.bytes()));
                }
                yield normalize(points);
            }
            case GT, GTE, LT, LTE -> {
                IndexKey.Key key = IndexKey.of(operand);
                if (key == null || key.bytes()[0] == IndexKey.T_NULL) {
                    yield null;
                }
                byte tag = key.bytes()[0];
                // borne exclusive seulement si la clé de l'opérande est exacte : sinon une valeur strictement plus
                // grande peut avoir la même clé (préfixe, arrondi) ; le filtre réévalué sur le document tranche
                boolean exclusive = key.exact() && (c.op() == Filter.Op.GT || c.op() == Filter.Op.LT);
                yield c.op() == Filter.Op.GT || c.op() == Filter.Op.GTE
                        ? List.of(new Index.Range(key.bytes(), IndexKey.max(tag), exclusive, false))
                        : List.of(new Index.Range(IndexKey.min(tag), key.bytes(), false, exclusive));
            }
            case NE -> null;
        };
    }

    private static List<Index.Range> intersect(List<Index.Range> a, List<Index.Range> b) {
        List<Index.Range> out = new ArrayList<>();
        for (Index.Range x : a) {
            for (Index.Range y : b) {
                int cl = IndexKey.compare(x.lo(), y.lo());
                byte[] lo = cl >= 0 ? x.lo() : y.lo();
                boolean loEx = cl > 0 ? x.loExclusive() : cl < 0 ? y.loExclusive() : x.loExclusive() || y.loExclusive();
                int ch = IndexKey.compare(x.hi(), y.hi());
                byte[] hi = ch <= 0 ? x.hi() : y.hi();
                boolean hiEx = ch < 0 ? x.hiExclusive() : ch > 0 ? y.hiExclusive() : x.hiExclusive() || y.hiExclusive();
                int c = IndexKey.compare(lo, hi);
                if (c < 0 || (c == 0 && !loEx && !hiEx)) {
                    out.add(new Index.Range(lo, hi, loEx, hiEx));
                }
            }
        }
        return normalize(out);
    }

    /** Trie les plages et fusionne celles qui se chevauchent. */
    private static List<Index.Range> normalize(List<Index.Range> ranges) {
        List<Index.Range> sorted = new ArrayList<>(ranges);
        sorted.sort((x, y) -> IndexKey.compare(x.lo(), y.lo()));
        List<Index.Range> out = new ArrayList<>();
        for (Index.Range r : sorted) {
            if (!out.isEmpty() && IndexKey.compare(r.lo(), out.get(out.size() - 1).hi()) <= 0) {
                // plages qui se touchent : on les fusionne en gardant les bornes les plus larges
                Index.Range last = out.remove(out.size() - 1);
                int ch = IndexKey.compare(r.hi(), last.hi());
                byte[] hi = ch > 0 ? r.hi() : last.hi();
                boolean hiEx = ch > 0 ? r.hiExclusive() : ch < 0 ? last.hiExclusive() : r.hiExclusive() && last.hiExclusive();
                boolean loEx = IndexKey.compare(r.lo(), last.lo()) == 0 ? r.loExclusive() && last.loExclusive() : last.loExclusive();
                out.add(new Index.Range(last.lo(), hi, loEx, hiEx));
            } else {
                out.add(r);
            }
        }
        return out;
    }
}
