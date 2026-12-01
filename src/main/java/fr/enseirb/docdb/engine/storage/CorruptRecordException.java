package fr.enseirb.docdb.engine.storage;

/** Ligne du journal illisible : CRC faux, JSON invalide ou champ obligatoire manquant. */
public class CorruptRecordException extends Exception {

    public CorruptRecordException(String message) {
        super(message);
    }

    public CorruptRecordException(String message, Throwable cause) {
        super(message, cause);
    }
}
