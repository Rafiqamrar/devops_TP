package fr.enseirb.docdb.engine.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.zip.CRC32;

/**
 * Convertit un {@link LogRecord} en ligne JSON du journal, et inversement.
 * <p>
 * Format d'une ligne (UTF-8, terminée par {@code \n}) :
 * <pre>{"op":"put","_id":"1","_v":1,"_ts":1732441200000,"doc":{...},"_crc":"1a2b3c4d"}</pre>
 * {@code _crc} est le CRC32 (8 caractères hexa) des octets de la ligne <em>sans</em> le suffixe
 * {@code ,"_crc":"xxxxxxxx"}. Comme ce suffixe a une longueur fixe, on vérifie le CRC directement sur les
 * octets bruts, avant de parser le JSON et sans dépendre de la façon dont Jackson re-sérialiserait la ligne.
 */
public final class RecordCodec {

    private static final byte[] CRC_PREFIX = ",\"_crc\":\"".getBytes(StandardCharsets.US_ASCII);
    private static final int CRC_HEX_LEN = 8;
    /** Longueur de {@code ,"_crc":"xxxxxxxx"}} : préfixe + 8 caractères hexa + guillemet + accolade fermante. */
    private static final int SUFFIX_LEN = CRC_PREFIX.length + CRC_HEX_LEN + 2;
    private static final HexFormat HEX = HexFormat.of();

    private final ObjectMapper mapper;

    public RecordCodec(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** Encode un enregistrement en une ligne complète, {@code \n} final compris. */
    public byte[] encode(LogRecord record) {
        ObjectNode node = mapper.createObjectNode();
        node.put("op", record.op().code());
        node.put("_id", record.id());
        node.put("_v", record.version());
        node.put("_ts", record.timestamp());
        if (record.isPut()) {
            node.set("doc", record.doc());
        }
        byte[] body;
        try {
            body = mapper.writeValueAsBytes(node);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("document non sérialisable", e);
        }
        // body = {...}. La ligne devient {...,"_crc":"xxxxxxxx"}\n : on retire l'accolade finale, on ajoute le suffixe.
        int head = body.length - 1;
        byte[] line = Arrays.copyOf(body, head + SUFFIX_LEN + 1);
        System.arraycopy(CRC_PREFIX, 0, line, head, CRC_PREFIX.length);
        byte[] hex = HEX.toHexDigits((int) crc(body, 0, body.length)).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(hex, 0, line, head + CRC_PREFIX.length, CRC_HEX_LEN);
        line[line.length - 3] = '"';
        line[line.length - 2] = '}';
        line[line.length - 1] = '\n';
        return line;
    }

    /**
     * Décode une ligne, sans son {@code \n}.
     *
     * @throws CorruptRecordException si le CRC est faux ou si la ligne n'est pas un enregistrement valide
     */
    public LogRecord decode(byte[] buf, int off, int len) throws CorruptRecordException {
        verifyCrc(buf, off, len);
        JsonNode node;
        try {
            node = mapper.readTree(buf, off, len);
        } catch (IOException e) {
            throw new CorruptRecordException("JSON invalide", e);
        }
        if (node == null || !node.isObject()) {
            throw new CorruptRecordException("la ligne n'est pas un objet JSON");
        }
        JsonNode op = node.get("op");
        JsonNode id = node.get("_id");
        JsonNode version = node.get("_v");
        JsonNode ts = node.get("_ts");
        if (op == null || !op.isTextual() || id == null || !id.isTextual()
                || version == null || !version.canConvertToLong() || ts == null || !ts.canConvertToLong()) {
            throw new CorruptRecordException("champ obligatoire manquant (op, _id, _v, _ts)");
        }
        LogRecord.Op operation;
        try {
            operation = LogRecord.Op.fromCode(op.textValue());
        } catch (IllegalArgumentException e) {
            throw new CorruptRecordException(e.getMessage());
        }
        ObjectNode doc = null;
        if (operation == LogRecord.Op.PUT) {
            if (!(node.get("doc") instanceof ObjectNode d)) {
                throw new CorruptRecordException("put sans document");
            }
            doc = d;
        }
        return new LogRecord(operation, id.textValue(), version.longValue(), ts.longValue(), doc);
    }

    private static void verifyCrc(byte[] buf, int off, int len) throws CorruptRecordException {
        if (len < SUFFIX_LEN + 2) {
            throw new CorruptRecordException("ligne trop courte");
        }
        int suffix = off + len - SUFFIX_LEN;
        if (!Arrays.equals(buf, suffix, suffix + CRC_PREFIX.length, CRC_PREFIX, 0, CRC_PREFIX.length)
                || buf[off + len - 2] != '"' || buf[off + len - 1] != '}') {
            throw new CorruptRecordException("champ _crc absent ou mal placé");
        }
        long expected;
        try {
            String hex = new String(buf, suffix + CRC_PREFIX.length, CRC_HEX_LEN, StandardCharsets.US_ASCII);
            expected = HEX.fromHexDigits(hex) & 0xFFFFFFFFL;
        } catch (IllegalArgumentException e) {
            throw new CorruptRecordException("_crc n'est pas hexadécimal");
        }
        CRC32 crc = new CRC32();
        crc.update(buf, off, suffix - off);
        crc.update('}');
        if (crc.getValue() != expected) {
            throw new CorruptRecordException("CRC invalide");
        }
    }

    private static long crc(byte[] buf, int off, int len) {
        CRC32 crc = new CRC32();
        crc.update(buf, off, len);
        return crc.getValue();
    }
}
