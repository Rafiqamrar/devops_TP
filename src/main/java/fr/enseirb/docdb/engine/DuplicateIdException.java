package fr.enseirb.docdb.engine;

/** Insertion d'un {@code _id} qui est déjà vivant dans la collection. */
public class DuplicateIdException extends DocDbException {

    private final String id;

    public DuplicateIdException(String id) {
        super("_id déjà présent : " + id);
        this.id = id;
    }

    public String id() {
        return id;
    }
}
