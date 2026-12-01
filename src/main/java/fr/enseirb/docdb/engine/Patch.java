package fr.enseirb.docdb.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;

/** La sémantique {@code $set} de {@code update}, partagée par une collection simple et une collection partitionnée. */
public final class Patch {

    private Patch() {
    }

    /** Accepte {@code {"a":1}} ou {@code {"$set":{"a":1}}}. Refuse les autres opérateurs et tout changement d'{@code _id}. */
    public static ObjectNode normalize(String id, ObjectNode patch) {
        if (patch == null) {
            throw new IllegalArgumentException("patch obligatoire");
        }
        JsonNode set = patch.get("$set");
        ObjectNode changes = patch;
        if (set != null) {
            if (patch.size() != 1 || !set.isObject()) {
                throw new IllegalArgumentException("seul l'opérateur $set est supporté");
            }
            changes = (ObjectNode) set;
        }
        changes = changes.deepCopy();
        for (Map.Entry<String, JsonNode> field : changes.properties()) {
            if (field.getKey().startsWith("$")) {
                throw new IllegalArgumentException("opérateur de mise à jour non supporté : " + field.getKey());
            }
        }
        JsonNode newId = changes.remove(FileDocumentStore.ID);
        if (newId != null && !newId.asText().equals(id)) {
            throw new IllegalArgumentException("_id ne peut pas être modifié");
        }
        changes.remove(FileDocumentStore.VERSION);
        return changes;
    }

    /** Applique des changements déjà normalisés sur {@code doc} (modifié en place). */
    public static void apply(ObjectNode doc, ObjectNode changes) {
        for (Map.Entry<String, JsonNode> change : changes.properties()) {
            setPath(doc, change.getKey(), change.getValue());
        }
    }

    /** {@code $set} avec notation pointée : crée les objets intermédiaires manquants. */
    static void setPath(ObjectNode root, String path, JsonNode value) {
        String[] segments = path.split("\\.", -1);
        ObjectNode current = root;
        for (int i = 0; i < segments.length; i++) {
            if (segments[i].isEmpty()) {
                throw new IllegalArgumentException("chemin invalide : '" + path + "'");
            }
            if (i == segments.length - 1) {
                current.set(segments[i], value);
                return;
            }
            JsonNode child = current.get(segments[i]);
            if (child == null || child.isNull()) {
                current = current.putObject(segments[i]);
            } else if (child instanceof ObjectNode object) {
                current = object;
            } else {
                throw new IllegalArgumentException("impossible de créer '" + path + "' : '" + segments[i] + "' n'est pas un objet");
            }
        }
    }
}
