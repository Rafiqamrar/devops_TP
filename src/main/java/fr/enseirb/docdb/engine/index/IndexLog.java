package fr.enseirb.docdb.engine.index;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Journal d'un index, {@code <champ>.idx.log} : des entrées de 32 octets ajoutées à la fin, par <b>groupes</b>.
 * Chaque ligne écrite dans {@code data.jsonl} produit un groupe :
 * <pre>
 * [DEAD ancienOffset]?  l'ancienne version du document n'est plus courante
 * [entrée vivante]*     les nouvelles clés (aucune pour un delete dans un index secondaire)
 * [MARK offset longueur] fin du groupe : l'index est à jour jusqu'à la fin de cette ligne
 * </pre>
 * Au redémarrage, on relit le journal groupe par groupe. Un groupe sans {@code MARK} (crash au milieu) ou une
 * entrée incohérente arrête la relecture : la fin du journal est tronquée, et les lignes de données qui manquent
 * seront rejouées depuis {@code data.jsonl}, qui reste la source de vérité.
 */
final class IndexLog implements Closeable {

    private static final System.Logger LOG = System.getLogger(IndexLog.class.getName());

    private final Path path;
    private final FileChannel channel;
    private long entries;
    private long bytesWritten;

    /**
     * Résultat d'une relecture.
     *
     * @param applied  entrées des groupes à appliquer au memtable, dans l'ordre (sans les MARK)
     * @param coverage fin de la dernière ligne de données couverte (fichier trié ou journal)
     */
    record Replay(List<IndexEntry> applied, long coverage) {
    }

    private IndexLog(Path path, FileChannel channel) {
        this.path = path;
        this.channel = channel;
    }

    static IndexLog open(Path path) throws IOException {
        FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ,
                StandardOpenOption.WRITE);
        IndexLog log = new IndexLog(path, channel);
        log.entries = channel.size() / IndexEntry.SIZE;
        return log;
    }

    /**
     * Relit le journal. Les groupes dont la ligne est déjà couverte par le fichier trié ({@code fileCoverage}) sont
     * ignorés : c'est le cas après un crash entre la fusion et le vidage du journal.
     */
    Replay replay(long fileCoverage, long dataSize) throws IOException {
        long size = channel.size();
        ByteBuffer all = ByteBuffer.allocate((int) (size - size % IndexEntry.SIZE));
        while (all.hasRemaining() && channel.read(all, all.position()) >= 0) {
            // lecture complète
        }
        all.flip();

        List<IndexEntry> applied = new ArrayList<>();
        List<IndexEntry> pending = new ArrayList<>();
        long coverage = fileCoverage;
        long lastMarkEnd = 0;
        long validEntries = 0;
        long index = 0;
        while (all.remaining() >= IndexEntry.SIZE) {
            IndexEntry e = IndexEntry.readFrom(all);
            index++;
            if ((e.flags() & ~IndexEntry.KNOWN_FLAGS) != 0) {
                break;
            }
            if (e.is(IndexEntry.MARK)) {
                if (!validGroup(pending, e, lastMarkEnd, dataSize)) {
                    break;
                }
                if (e.end() > fileCoverage) {
                    applied.addAll(pending);
                    coverage = Math.max(coverage, e.end());
                }
                lastMarkEnd = e.end();
                pending.clear();
                validEntries = index;
            } else {
                pending.add(e);
            }
        }
        if (validEntries * IndexEntry.SIZE < size) {
            long dropped = size - validEntries * IndexEntry.SIZE;
            LOG.log(System.Logger.Level.WARNING, () -> path + " : fin du journal incomplète ou incohérente ("
                    + dropped + " octets ignorés), elle sera rejouée depuis data.jsonl");
            channel.truncate(validEntries * IndexEntry.SIZE);
        }
        entries = validEntries;
        return new Replay(applied, coverage);
    }

    /** Un groupe est valide si ses entrées désignent la ligne du MARK (vivantes) ou une ligne plus ancienne (DEAD). */
    private static boolean validGroup(List<IndexEntry> group, IndexEntry mark, long lastMarkEnd, long dataSize) {
        if (mark.length() <= 0 || mark.offset() < lastMarkEnd || mark.end() > dataSize) {
            return false;
        }
        for (IndexEntry e : group) {
            if (e.is(IndexEntry.MARK)) {
                return false;
            }
            if (e.is(IndexEntry.DEAD)) {
                if (e.offset() < 0 || e.offset() >= mark.offset()) {
                    return false;
                }
            } else if (e.offset() != mark.offset() || e.length() != mark.length() || !knownType(e.key()[0])) {
                return false;
            }
        }
        return true;
    }

    private static boolean knownType(byte tag) {
        return tag == IndexKey.T_NULL || tag == IndexKey.T_NUMBER || tag == IndexKey.T_STRING || tag == IndexKey.T_BOOL;
    }

    /** Ajoute des groupes complets en un seul {@code write}. Pas de {@code fsync} : en cas de perte, on rejoue data.jsonl. */
    void append(List<IndexEntry> groups) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(groups.size() * IndexEntry.SIZE);
        for (IndexEntry e : groups) {
            e.writeTo(buffer);
        }
        buffer.flip();
        long position = entries * IndexEntry.SIZE;
        while (buffer.hasRemaining()) {
            position += channel.write(buffer, position);
        }
        entries += groups.size();
        bytesWritten += (long) groups.size() * IndexEntry.SIZE;
    }

    long bytesWritten() {
        return bytesWritten;
    }

    long entries() {
        return entries;
    }

    /** Vide le journal (après une fusion ou une reconstruction). */
    void reset() throws IOException {
        channel.truncate(0);
        channel.force(true);
        entries = 0;
    }

    void force() throws IOException {
        channel.force(false);
    }

    @Override
    public void close() throws IOException {
        if (channel.isOpen()) {
            channel.force(false);
            channel.close();
        }
    }
}
