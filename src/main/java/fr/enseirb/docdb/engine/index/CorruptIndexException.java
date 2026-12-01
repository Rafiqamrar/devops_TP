package fr.enseirb.docdb.engine.index;

import java.io.IOException;

/** Fichier d'index illisible ou incohérent : il sera reconstruit depuis {@code data.jsonl}. */
public final class CorruptIndexException extends IOException {

    public CorruptIndexException(String message) {
        super(message);
    }
}
