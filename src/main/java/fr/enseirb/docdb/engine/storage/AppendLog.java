package fr.enseirb.docdb.engine.storage;

import fr.enseirb.docdb.engine.FsyncMode;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;

/**
 * Fichier journal en ajout seul : on écrit toujours à la fin et on ne modifie jamais une ligne existante.
 * <p>
 * Chaque {@code append} renvoie l'offset de la ligne écrite (ce que gardera l'index de l'étape 2).
 * À l'ouverture, une dernière ligne tronquée (crash pendant une écriture) est retirée.
 * <p>
 * Pas thread-safe : c'est la collection qui sérialise les écritures (verrou d'écriture).
 */
public final class AppendLog implements Closeable {

    private static final System.Logger LOG = System.getLogger(AppendLog.class.getName());

    private final Path path;
    private final FsyncMode fsync;
    private final int syncEvery;
    private FileChannel channel;
    private long size;
    private long bytesWritten;
    private int unsyncedLines;

    private AppendLog(Path path, FsyncMode fsync, int syncEvery) throws IOException {
        this.path = path;
        this.fsync = fsync;
        this.syncEvery = syncEvery;
        openChannel();
    }

    /**
     * Ouvre (ou crée) le journal et retire une éventuelle dernière ligne incomplète.
     *
     * @param syncEvery en mode {@link FsyncMode#BATCH}, nombre de lignes entre deux {@code force()}
     */
    public static AppendLog open(Path path, FsyncMode fsync, int syncEvery) throws IOException {
        Files.createDirectories(path.toAbsolutePath().getParent());
        repairTail(path);
        return new AppendLog(path, fsync, syncEvery);
    }

    public Path path() {
        return path;
    }

    /** Octets ajoutés depuis l'ouverture. */
    public long bytesWritten() {
        return bytesWritten;
    }

    /** Taille du journal : offset où sera écrite la prochaine ligne. */
    public long size() {
        return size;
    }

    /** Ajoute une ligne (qui doit finir par {@code \n}) et renvoie son offset. */
    public long append(byte[] line) throws IOException {
        long offset = size;
        writeFully(ByteBuffer.wrap(line));
        size += line.length;
        bytesWritten += line.length;
        if (fsync == FsyncMode.ALWAYS) {
            channel.force(true);
        } else if (++unsyncedLines >= syncEvery) {
            force();
        }
        return offset;
    }

    /** Ajoute plusieurs lignes en un seul {@code write} suivi d'un seul {@code force()}. Renvoie l'offset de chaque ligne. */
    public long[] appendAll(List<byte[]> lines) throws IOException {
        long[] offsets = new long[lines.size()];
        int total = 0;
        for (byte[] line : lines) {
            total += line.length;
        }
        ByteBuffer buffer = ByteBuffer.allocate(total);
        long offset = size;
        for (int i = 0; i < lines.size(); i++) {
            offsets[i] = offset;
            offset += lines.get(i).length;
            buffer.put(lines.get(i));
        }
        buffer.flip();
        writeFully(buffer);
        bytesWritten += offset - size;
        size = offset;
        force();
        return offsets;
    }

    /** Force l'écriture physique de tout ce qui a déjà été écrit. */
    public void force() throws IOException {
        channel.force(true);
        unsyncedLines = 0;
    }

    /**
     * Remplace le journal par {@code compacted} : {@code force} du fichier compacté, puis renommage atomique, puis
     * {@code fsync} du répertoire. Si on crashe avant le renommage, l'ancien journal reste intact. Si on crashe
     * après, le nouveau est complet.
     */
    public void replaceWith(Path compacted) throws IOException {
        try (FileChannel ch = FileChannel.open(compacted, StandardOpenOption.WRITE)) {
            ch.force(true);
        }
        force();
        channel.close();
        try {
            Files.move(compacted, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            syncDirectory(path.toAbsolutePath().getParent());
        } finally {
            openChannel();
        }
    }

    @Override
    public void close() throws IOException {
        if (channel.isOpen()) {
            force();
            channel.close();
        }
    }

    private void openChannel() throws IOException {
        channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        size = channel.size();
        unsyncedLines = 0;
    }

    private void writeFully(ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    /** Si le fichier ne finit pas par {@code \n}, le tronque juste après le dernier {@code \n}. */
    static void repairTail(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            long size = ch.size();
            if (size == 0 || lastByte(ch, size) == '\n') {
                return;
            }
            long validEnd = findLastNewline(ch, size) + 1; // 0 s'il n'y a aucun \n
            LOG.log(System.Logger.Level.WARNING, () -> path + " : dernière ligne incomplète (" + (size - validEnd)
                    + " octets), fichier tronqué à " + validEnd + " octets");
            ch.truncate(validEnd);
            ch.force(true);
        }
    }

    private static byte lastByte(FileChannel ch, long size) throws IOException {
        ByteBuffer one = ByteBuffer.allocate(1);
        ch.read(one, size - 1);
        return one.get(0);
    }

    /** Remonte le fichier par blocs depuis la fin ; renvoie la position du dernier {@code \n}, ou -1. */
    private static long findLastNewline(FileChannel ch, long size) throws IOException {
        ByteBuffer block = ByteBuffer.allocate(8192);
        long end = size;
        while (end > 0) {
            long start = Math.max(0, end - block.capacity());
            block.clear().limit((int) (end - start));
            while (block.hasRemaining() && ch.read(block, start + block.position()) > 0) {
                // lecture complète du bloc
            }
            for (int i = block.position() - 1; i >= 0; i--) {
                if (block.get(i) == '\n') {
                    return start + i;
                }
            }
            end = start;
        }
        return -1;
    }

    /** {@code fsync} du répertoire pour rendre le renommage durable. Pas possible partout (Windows) : au mieux. */
    private static void syncDirectory(Path dir) {
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException | UnsupportedOperationException e) {
            LOG.log(System.Logger.Level.DEBUG, () -> "fsync du répertoire impossible : " + e.getMessage());
        }
    }
}
