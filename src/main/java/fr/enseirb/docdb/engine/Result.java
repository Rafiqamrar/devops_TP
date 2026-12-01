package fr.enseirb.docdb.engine;

/** Le résultat d'une lecture, accompagné de ce qu'elle a coûté. */
public record Result<T>(T value, QueryStats stats) {
}
