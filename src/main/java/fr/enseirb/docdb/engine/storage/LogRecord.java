package fr.enseirb.docdb.engine.storage;

import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Une ligne du journal : une opération sur un document.
 *
 * @param op        {@code put} (nouvelle version complète) ou {@code del} (tombstone)
 * @param id        {@code _id} du document
 * @param version   {@code _v} : version, strictement croissante pour un même {@code _id}
 * @param timestamp {@code _ts} : heure d'écriture (ms depuis l'epoch)
 * @param doc       document complet pour un {@code put}, {@code null} pour un {@code del}
 */
public record LogRecord(Op op, String id, long version, long timestamp, ObjectNode doc) {

    public enum Op {
        PUT("put"), DEL("del");

        private final String code;

        Op(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }

        public static Op fromCode(String code) {
            return switch (code) {
                case "put" -> PUT;
                case "del" -> DEL;
                default -> throw new IllegalArgumentException("op inconnue : " + code);
            };
        }
    }

    public static LogRecord put(String id, long version, long timestamp, ObjectNode doc) {
        return new LogRecord(Op.PUT, id, version, timestamp, doc);
    }

    public static LogRecord del(String id, long version, long timestamp) {
        return new LogRecord(Op.DEL, id, version, timestamp, null);
    }

    public boolean isPut() {
        return op == Op.PUT;
    }
}
