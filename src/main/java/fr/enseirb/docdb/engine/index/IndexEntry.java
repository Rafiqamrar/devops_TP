package fr.enseirb.docdb.engine.index;

import java.nio.ByteBuffer;
import java.util.Comparator;

/**
 * Une entrée d'index de 32 octets : {@code clé (16) | offset dans data.jsonl (8) | longueur de la ligne (4) | flags (4)}.
 * <p>
 * Dans le fichier trié, les entrées sont rangées par {@code (clé, offset)}. Le journal {@code .idx.log} utilise le
 * même format, avec deux flags en plus : {@link #DEAD} (la ligne à cet offset n'est plus la version courante) et
 * {@link #MARK} (fin du groupe d'entrées produit par une ligne de données : l'index est à jour jusqu'à elle).
 */
public record IndexEntry(byte[] key, long offset, int length, int flags) {

    public static final int SIZE = 32;

    /** Index primaire : la ligne pointée est un tombstone ({@code del}). */
    public static final int TOMBSTONE = 1;
    /** La clé n'est pas exacte (chaîne tronquée, grand entier) : relire le document pour comparer. */
    public static final int TRUNCATED = 2;
    /** Journal seulement : toutes les entrées de cet offset sont mortes. */
    public static final int DEAD = 4;
    /** Journal seulement : fin d'un groupe, l'index couvre {@code data.jsonl} jusqu'à {@code offset + length}. */
    public static final int MARK = 8;
    /** La valeur venait d'un tableau (l'index devient multikey). */
    public static final int ARRAY = 16;

    static final int KNOWN_FLAGS = TOMBSTONE | TRUNCATED | DEAD | MARK | ARRAY;

    /** Tri par clé (octets non signés), puis par offset. */
    public static final Comparator<IndexEntry> ORDER = (a, b) -> {
        int c = IndexKey.compare(a.key, b.key);
        return c != 0 ? c : Long.compare(a.offset, b.offset);
    };

    public boolean is(int flag) {
        return (flags & flag) != 0;
    }

    /** Fin de la ligne pointée dans {@code data.jsonl}. */
    public long end() {
        return offset + length;
    }

    void writeTo(ByteBuffer buffer) {
        buffer.put(key).putLong(offset).putInt(length).putInt(flags);
    }

    static IndexEntry readFrom(ByteBuffer buffer) {
        byte[] key = new byte[IndexKey.SIZE];
        buffer.get(key);
        return new IndexEntry(key, buffer.getLong(), buffer.getInt(), buffer.getInt());
    }

    /** Bornes pour chercher toutes les entrées d'une clé dans une structure triée par {@link #ORDER}. */
    static IndexEntry lowest(byte[] key) {
        return new IndexEntry(key, Long.MIN_VALUE, 0, 0);
    }

    static IndexEntry highest(byte[] key) {
        return new IndexEntry(key, Long.MAX_VALUE, 0, 0);
    }

    static IndexEntry dead(long offset) {
        return new IndexEntry(new byte[IndexKey.SIZE], offset, 0, DEAD);
    }

    static IndexEntry mark(long offset, int length) {
        return new IndexEntry(new byte[IndexKey.SIZE], offset, length, MARK);
    }
}
