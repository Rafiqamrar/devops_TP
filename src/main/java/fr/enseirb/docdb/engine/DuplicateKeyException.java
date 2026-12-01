package fr.enseirb.docdb.engine;

/** Violation d'un index unique (HTTP 409 quand l'API REST existera). */
public final class DuplicateKeyException extends DocDbException {

    private final String field;
    private final String value;
    private final String existingId;

    public DuplicateKeyException(String field, String value, String existingId) {
        super("valeur déjà présente pour l'index unique " + field + " : " + value + " (document " + existingId + ")");
        this.field = field;
        this.value = value;
        this.existingId = existingId;
    }

    public String field() {
        return field;
    }

    public String value() {
        return value;
    }

    public String existingId() {
        return existingId;
    }
}
