package fr.enseirb.docdb.engine.storage;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * Découpe un flux en lignes ({@code \n}) et donne l'offset de chaque ligne dans le fichier. Lit par blocs de
 * 64 Ko, sans décoder les octets en caractères. Une ligne qui tient dans un bloc est passée sans copie.
 */
public final class LogScanner {

    private static final int CHUNK = 64 * 1024;

    /** Reçoit une ligne, sans son {@code \n}. Le tableau {@code buf} est réutilisé : ne pas le garder après l'appel. */
    @FunctionalInterface
    public interface LineHandler {
        void onLine(long offset, byte[] buf, int off, int len) throws IOException;
    }

    private LogScanner() {
    }

    /**
     * Lit au plus {@code limit} octets et appelle {@code handler} pour chaque ligne complète.
     * Une fin sans {@code \n} (ligne tronquée) est ignorée.
     *
     * @return nombre d'octets consommés par des lignes complètes
     */
    public static long scan(InputStream in, long limit, LineHandler handler) throws IOException {
        byte[] chunk = new byte[CHUNK];
        byte[] carry = new byte[0];   // début d'une ligne coupée entre deux blocs
        int carryLen = 0;
        long position = 0;            // offset du premier octet de chunk dans le fichier
        long lineStart = 0;           // offset de la ligne en cours
        long remaining = limit;

        while (remaining > 0) {
            int n = in.read(chunk, 0, (int) Math.min(CHUNK, remaining));
            if (n < 0) {
                break;
            }
            remaining -= n;
            int start = 0;
            for (int i = 0; i < n; i++) {
                if (chunk[i] != '\n') {
                    continue;
                }
                if (carryLen == 0) {
                    handler.onLine(lineStart, chunk, start, i - start);
                } else {
                    carry = append(carry, carryLen, chunk, start, i - start);
                    carryLen += i - start;
                    handler.onLine(lineStart, carry, 0, carryLen);
                    carryLen = 0;
                }
                start = i + 1;
                lineStart = position + start;
            }
            if (start < n) {
                carry = append(carry, carryLen, chunk, start, n - start);
                carryLen += n - start;
            }
            position += n;
        }
        return lineStart;
    }

    private static byte[] append(byte[] dst, int dstLen, byte[] src, int off, int len) {
        if (dstLen + len > dst.length) {
            dst = Arrays.copyOf(dst, Math.max(dstLen + len, dst.length * 2));
        }
        System.arraycopy(src, off, dst, dstLen, len);
        return dst;
    }
}
