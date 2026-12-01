package fr.enseirb.docdb.engine.partition;

/**
 * MurmurHash3, variante x86 32 bits (Austin Appleby, domaine public), écrite à la main.
 * <p>
 * Le numéro de partition d'un document est écrit sur le disque (le dossier où il est rangé) : le hachage doit donc
 * donner le même résultat sur toutes les JVM et pour toujours. Ce n'est pas garanti par {@code String.hashCode()} pour
 * tous les types, ni par {@code Object.hashCode()}. MurmurHash3 est stable, rapide et répartit bien les clés.
 */
public final class Murmur3 {

    private static final int C1 = 0xcc9e2d51;
    private static final int C2 = 0x1b873593;

    private Murmur3() {
    }

    public static int hash32(byte[] data, int seed) {
        int h1 = seed;
        int len = data.length;
        int i = 0;
        for (; i + 4 <= len; i += 4) {
            int k1 = (data[i] & 0xff) | ((data[i + 1] & 0xff) << 8) | ((data[i + 2] & 0xff) << 16) | (data[i + 3] << 24);
            h1 ^= mixK1(k1);
            h1 = Integer.rotateLeft(h1, 13);
            h1 = h1 * 5 + 0xe6546b64;
        }
        int k1 = 0;
        switch (len & 3) {
            case 3:
                k1 ^= (data[i + 2] & 0xff) << 16;
                // fall through
            case 2:
                k1 ^= (data[i + 1] & 0xff) << 8;
                // fall through
            case 1:
                k1 ^= data[i] & 0xff;
                h1 ^= mixK1(k1);
                break;
            default:
                break;
        }
        h1 ^= len;
        h1 ^= h1 >>> 16;
        h1 *= 0x85ebca6b;
        h1 ^= h1 >>> 13;
        h1 *= 0xc2b2ae35;
        h1 ^= h1 >>> 16;
        return h1;
    }

    private static int mixK1(int k1) {
        k1 *= C1;
        k1 = Integer.rotateLeft(k1, 15);
        return k1 * C2;
    }
}
