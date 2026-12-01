package fr.enseirb.docdb.engine.index;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.function.Consumer;

/**
 * Le fichier trié d'un index, {@code <champ>.idx}. Il n'est jamais modifié : une fusion en écrit un nouveau à côté,
 * puis le renomme de façon atomique.
 * <pre>
 * [en-tête 64 o] "DDBIDX01" (8) | champ UTF-8 (32) | type de clé (1) | unique (1) | multikey (1) | réservé (5)
 *                | nombre d'entrées (8) | couverture : data.jsonl est indexé jusqu'à cet offset (8)
 * [entrée 32 o]  clé (16) | offset (8) | longueur (4) | flags (4)      ← triées par (clé, offset)
 * </pre>
 * Les entrées ont une taille fixe : l'entrée {@code i} est à l'octet {@code 64 + 32·i}, ce qui permet une recherche
 * dichotomique directement sur le disque avec {@code FileChannel.read(buffer, position)}, sans charger l'index.
 */
public final class SortedIndexFile implements Closeable {

    public static final int HEADER_SIZE = 64;
    static final byte[] MAGIC = "DDBIDX01".getBytes(StandardCharsets.US_ASCII);
    static final int FIELD_BYTES = 32;
    /** Type de clé : octet de type + 15 octets de valeur (voir {@link IndexKey}). */
    static final byte KEY_TYPE_TAGGED = 1;
    private static final int MAX_CHUNK = 256;

    /** Contenu de l'en-tête. */
    public record Header(String field, boolean unique, boolean multikey, long count, long coveredUpTo) {
    }

    private final Path path;
    private final String name;
    private final FileChannel channel;
    private final Header header;

    private SortedIndexFile(Path path, FileChannel channel, Header header) {
        this.path = path;
        this.name = path.getFileName().toString();
        this.channel = channel;
        this.header = header;
    }

    /** Ouvre et vérifie le fichier : magic, champ attendu, taille cohérente avec le nombre d'entrées. */
    public static SortedIndexFile open(Path path, String expectedField) throws IOException {
        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
        try {
            long size = channel.size();
            if (size < HEADER_SIZE) {
                throw new CorruptIndexException(path + " : fichier trop court");
            }
            ByteBuffer h = ByteBuffer.allocate(HEADER_SIZE);
            readFully(channel, h, 0);
            h.flip();
            byte[] magic = new byte[MAGIC.length];
            h.get(magic);
            if (!Arrays.equals(magic, MAGIC)) {
                throw new CorruptIndexException(path + " : magic invalide");
            }
            byte[] fieldBytes = new byte[FIELD_BYTES];
            h.get(fieldBytes);
            int len = 0;
            while (len < FIELD_BYTES && fieldBytes[len] != 0) {
                len++;
            }
            String field = new String(fieldBytes, 0, len, StandardCharsets.UTF_8);
            byte keyType = h.get();
            boolean unique = h.get() != 0;
            boolean multikey = h.get() != 0;
            h.position(48);
            long count = h.getLong();
            long covered = h.getLong();
            if (!field.equals(expectedField)) {
                throw new CorruptIndexException(path + " : index du champ '" + field + "', '" + expectedField + "' attendu");
            }
            if (keyType != KEY_TYPE_TAGGED || count < 0 || covered < 0
                    || size != HEADER_SIZE + count * IndexEntry.SIZE) {
                throw new CorruptIndexException(path + " : en-tête incohérent (" + count + " entrées, " + size + " octets)");
            }
            return new SortedIndexFile(path, channel, new Header(field, unique, multikey, count, covered));
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /**
     * Écrit un fichier trié complet dans {@code target.tmp}, le force sur le disque, puis le renomme en
     * {@code target} (atomique : un lecteur voit l'ancien fichier ou le nouveau, jamais un fichier à moitié écrit).
     *
     * @param sorted entrées déjà triées par {@link IndexEntry#ORDER} (vérifié)
     * @return nombre d'entrées écrites
     */
    public static long write(Path target, String field, boolean unique, boolean multikey, long coveredUpTo,
                             Iterator<IndexEntry> sorted) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        long count = 0;
        try (FileChannel out = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.allocate(IndexEntry.SIZE * 2048);
            long position = HEADER_SIZE;
            IndexEntry previous = null;
            while (sorted.hasNext()) {
                IndexEntry e = sorted.next();
                if (previous != null && IndexEntry.ORDER.compare(previous, e) > 0) {
                    throw new IllegalStateException("entrées non triées pour l'index " + field);
                }
                previous = e;
                e.writeTo(buffer);
                count++;
                if (!buffer.hasRemaining()) {
                    buffer.flip();
                    position += writeFully(out, buffer, position);
                    buffer.clear();
                }
            }
            buffer.flip();
            writeFully(out, buffer, position);
            writeFully(out, header(field, unique, multikey, count, coveredUpTo), 0);
            out.force(true);
        }
        Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        return count;
    }

    public Header header() {
        return header;
    }

    public long count() {
        return header.count();
    }

    public long coveredUpTo() {
        return header.coveredUpTo();
    }

    public long sizeBytes() {
        return HEADER_SIZE + header.count() * IndexEntry.SIZE;
    }

    /** Position de la première entrée dont la clé est {@code >= key} (dichotomie : ~log2(n) lectures de 32 octets). */
    public long lowerBound(byte[] key, IoStats io) throws IOException {
        long lo = 0;
        long hi = header.count();
        while (lo < hi) {
            long mid = (lo + hi) >>> 1;
            if (IndexKey.compare(entryAt(mid, io).key(), key) < 0) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /** Position de la première entrée dont la clé est {@code > key}. */
    public long upperBound(byte[] key, IoStats io) throws IOException {
        long lo = 0;
        long hi = header.count();
        while (lo < hi) {
            long mid = (lo + hi) >>> 1;
            if (IndexKey.compare(entryAt(mid, io).key(), key) <= 0) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /** Lit séquentiellement les entrées {@code [from, to)}, par blocs. */
    public void read(long from, long to, IoStats io, Consumer<IndexEntry> sink) throws IOException {
        long pos = from;
        while (pos < to) {
            int n = (int) Math.min(MAX_CHUNK, to - pos);
            ByteBuffer chunk = readEntries(pos, n, io);
            for (int i = 0; i < n; i++) {
                sink.accept(IndexEntry.readFrom(chunk));
            }
            pos += n;
        }
    }

    /**
     * Lit les entrées à partir de {@code from} tant que leur clé est {@code <= maxKey}. Les blocs grandissent
     * (1, 2, 4… entrées) : une recherche d'égalité qui ne trouve qu'une entrée ne lit presque rien de plus.
     *
     * @return nombre d'entrées dont la clé était {@code <= maxKey}
     */
    public long readWhile(long from, byte[] maxKey, IoStats io, Consumer<IndexEntry> sink) throws IOException {
        long pos = from;
        long matched = 0;
        int chunkSize = 1;
        while (pos < header.count()) {
            int n = (int) Math.min(chunkSize, header.count() - pos);
            ByteBuffer chunk = readEntries(pos, n, io);
            for (int i = 0; i < n; i++) {
                IndexEntry e = IndexEntry.readFrom(chunk);
                if (IndexKey.compare(e.key(), maxKey) > 0) {
                    return matched;
                }
                sink.accept(e);
                matched++;
            }
            pos += n;
            chunkSize = Math.min(MAX_CHUNK, chunkSize * 2);
        }
        return matched;
    }

    /** Toutes les entrées dans l'ordre, sans compter les octets (pour une fusion). */
    public Iterator<IndexEntry> iterator() {
        return new Iterator<>() {
            private long pos;
            private ByteBuffer chunk;
            private int remaining;

            @Override
            public boolean hasNext() {
                return pos < header.count() || remaining > 0;
            }

            @Override
            public IndexEntry next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                if (remaining == 0) {
                    int n = (int) Math.min(2048, header.count() - pos);
                    try {
                        chunk = readEntries(pos, n, null);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                    pos += n;
                    remaining = n;
                }
                remaining--;
                return IndexEntry.readFrom(chunk);
            }
        };
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }

    private IndexEntry entryAt(long pos, IoStats io) throws IOException {
        return IndexEntry.readFrom(readEntries(pos, 1, io));
    }

    private ByteBuffer readEntries(long pos, int n, IoStats io) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(n * IndexEntry.SIZE);
        readFully(channel, buffer, HEADER_SIZE + pos * IndexEntry.SIZE);
        if (io != null) {
            io.indexRead(name, buffer.capacity());
        }
        buffer.flip();
        return buffer;
    }

    private static ByteBuffer header(String field, boolean unique, boolean multikey, long count, long coveredUpTo) {
        byte[] fieldBytes = field.getBytes(StandardCharsets.UTF_8);
        if (fieldBytes.length > FIELD_BYTES) {
            throw new IllegalArgumentException("nom de champ trop long pour un index (32 octets max) : " + field);
        }
        ByteBuffer h = ByteBuffer.allocate(HEADER_SIZE);
        h.put(MAGIC);
        h.put(Arrays.copyOf(fieldBytes, FIELD_BYTES));
        h.put(KEY_TYPE_TAGGED);
        h.put((byte) (unique ? 1 : 0));
        h.put((byte) (multikey ? 1 : 0));
        h.position(48);
        h.putLong(count);
        h.putLong(coveredUpTo);
        h.flip();
        return h;
    }

    private static void readFully(FileChannel channel, ByteBuffer buffer, long position) throws IOException {
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, position + buffer.position()) < 0) {
                throw new CorruptIndexException("fin de fichier inattendue");
            }
        }
    }

    private static int writeFully(FileChannel channel, ByteBuffer buffer, long position) throws IOException {
        int written = 0;
        while (buffer.hasRemaining()) {
            written += channel.write(buffer, position + written);
        }
        return written;
    }

    @Override
    public String toString() {
        return path.toString();
    }
}
