package fr.enseirb.docdb.engine;

/** Erreur du moteur (entrée/sortie, état incohérent…). */
public class DocDbException extends RuntimeException {

    public DocDbException(String message) {
        super(message);
    }

    public DocDbException(String message, Throwable cause) {
        super(message, cause);
    }
}
