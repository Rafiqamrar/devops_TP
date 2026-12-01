package fr.enseirb.docdb.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static fr.enseirb.docdb.engine.FileDocumentStoreTest.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FilterTest {

    private static final ObjectNode POST = json("""
            {"_id":"42","PostTypeId":1,"Score":120,"Ratio":2.5,"OwnerUserId":41,
             "Title":"How to use NIO?","CreationDate":"2010-07-19T19:12:12.510",
             "Tags":["java","nio"],"owner":{"name":"bob","address":{"city":"Bordeaux"}},
             "Closed":false,"Nothing":null}""");

    private static boolean matches(String filter, ObjectNode doc) {
        return Filter.parse(filter).matches(doc);
    }

    private static boolean matches(String filter) {
        return matches(filter, POST);
    }

    @Test
    void equality() {
        assertThat(matches("{\"OwnerUserId\":41}")).isTrue();
        assertThat(matches("{\"OwnerUserId\":41.0}")).isTrue();      // int vs double
        assertThat(matches("{\"OwnerUserId\":42}")).isFalse();
        assertThat(matches("{\"OwnerUserId\":\"41\"}")).isFalse();   // chaîne ≠ nombre
        assertThat(matches("{\"Title\":\"How to use NIO?\"}")).isTrue();
        assertThat(matches("{\"Closed\":false}")).isTrue();
        assertThat(matches("{\"_id\":\"42\"}")).isTrue();
        assertThat(matches("{\"OwnerUserId\":{\"$eq\":41}}")).isTrue();
        assertThat(matches("{\"owner\":{\"name\":\"bob\",\"address\":{\"city\":\"Bordeaux\"}}}")).isTrue();
    }

    @Test
    void numericComparisons() {
        assertThat(matches("{\"Score\":{\"$gt\":100}}")).isTrue();
        assertThat(matches("{\"Score\":{\"$gt\":120}}")).isFalse();
        assertThat(matches("{\"Score\":{\"$gte\":120}}")).isTrue();
        assertThat(matches("{\"Score\":{\"$lt\":120.5}}")).isTrue();  // int vs double
        assertThat(matches("{\"Score\":{\"$lte\":119.99}}")).isFalse();
        assertThat(matches("{\"Ratio\":{\"$gt\":2}}")).isTrue();      // double vs int
        assertThat(matches("{\"Score\":{\"$gte\":100,\"$lt\":200}}")).isTrue();
        assertThat(matches("{\"Score\":{\"$gte\":100,\"$lt\":110}}")).isFalse();
        assertThat(matches("{\"n\":{\"$gt\":9007199254740992}}", json("{\"n\":9007199254740993}"))).isTrue(); // pas de perte en double
        assertThat(matches("{\"Score\":{\"$gt\":\"100\"}}")).isFalse(); // types différents : jamais vrai
    }

    @Test
    void stringComparisonsAreLexicographic() {
        assertThat(matches("{\"CreationDate\":{\"$gte\":\"2010-01-01\",\"$lt\":\"2011-01-01\"}}")).isTrue();
        assertThat(matches("{\"CreationDate\":{\"$gt\":\"2010-07-20\"}}")).isFalse();
        assertThat(matches("{\"Title\":{\"$lt\":\"I\"}}")).isTrue();
    }

    @Test
    void inOperator() {
        assertThat(matches("{\"PostTypeId\":{\"$in\":[1,2]}}")).isTrue();
        assertThat(matches("{\"PostTypeId\":{\"$in\":[2,3]}}")).isFalse();
        assertThat(matches("{\"PostTypeId\":{\"$in\":[1.0]}}")).isTrue();
        assertThat(matches("{\"Tags\":{\"$in\":[\"python\",\"nio\"]}}")).isTrue();   // un élément du tableau suffit
        assertThat(matches("{\"Missing\":{\"$in\":[null]}}")).isTrue();
    }

    @Test
    void notEqual() {
        assertThat(matches("{\"OwnerUserId\":{\"$ne\":41}}")).isFalse();
        assertThat(matches("{\"OwnerUserId\":{\"$ne\":7}}")).isTrue();
        assertThat(matches("{\"Missing\":{\"$ne\":7}}")).isTrue();     // un champ absent est différent de 7
        assertThat(matches("{\"Tags\":{\"$ne\":\"java\"}}")).isFalse(); // le tableau contient java
        assertThat(matches("{\"Nothing\":{\"$ne\":null}}")).isFalse();
        assertThat(matches("{\"Score\":{\"$ne\":null}}")).isTrue();
    }

    @Test
    void implicitAndBetweenFields() {
        assertThat(matches("{\"PostTypeId\":1,\"Score\":{\"$gt\":100},\"OwnerUserId\":41}")).isTrue();
        assertThat(matches("{\"PostTypeId\":1,\"Score\":{\"$gt\":100},\"OwnerUserId\":40}")).isFalse();
        assertThat(matches("{\"PostTypeId\":2,\"Score\":{\"$gt\":100}}")).isFalse();
    }

    @Test
    void missingFields() {
        assertThat(matches("{\"Missing\":1}")).isFalse();
        assertThat(matches("{\"Missing\":{\"$gt\":0}}")).isFalse();
        assertThat(matches("{\"Missing\":{\"$lt\":0}}")).isFalse();
        assertThat(matches("{\"Missing\":null}")).isTrue();            // absent ou null
        assertThat(matches("{\"Nothing\":null}")).isTrue();
        assertThat(matches("{\"owner.missing.deep\":1}")).isFalse();
        assertThat(matches("{\"Score.inside\":1}")).isFalse();         // on ne descend pas dans un scalaire
    }

    @Test
    void dottedNotation() {
        assertThat(matches("{\"owner.name\":\"bob\"}")).isTrue();
        assertThat(matches("{\"owner.address.city\":\"Bordeaux\"}")).isTrue();
        assertThat(matches("{\"owner.address.city\":{\"$in\":[\"Paris\",\"Lyon\"]}}")).isFalse();
        assertThat(matches("{\"Tags.0\":\"java\"}")).isTrue();
        assertThat(matches("{\"Tags.1\":\"java\"}")).isFalse();
    }

    @Test
    void arrayFieldsMatchAnyElement() {
        assertThat(matches("{\"Tags\":\"java\"}")).isTrue();
        assertThat(matches("{\"Tags\":\"python\"}")).isFalse();
        assertThat(matches("{\"Tags\":[\"java\",\"nio\"]}")).isTrue();
        assertThat(matches("{\"Tags\":[\"nio\",\"java\"]}")).isFalse(); // un tableau littéral doit être égal, ordre compris
        assertThat(matches("{\"scores\":{\"$gt\":10}}", json("{\"scores\":[1,5,12]}"))).isTrue();
    }

    @Test
    void emptyFilterMatchesEverything() {
        assertThat(Filter.parse("{}").matches(POST)).isTrue();
        assertThat(Filter.all().matches(json("{}"))).isTrue();
        assertThat(Filter.parse("{}").isEmpty()).isTrue();
    }

    @Test
    void invalidFiltersAreRejected() {
        assertThatThrownBy(() -> Filter.parse("{\"Score\":{\"$regex\":\"a\"}}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Filter.parse("{\"Score\":{\"$in\":3}}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Filter.parse("{\"Score\":{\"$gt\":1,\"x\":2}}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Filter.parse("{\"$or\":[]}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Filter.parse("[1,2]")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Filter.parse("{not json")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Filter.parse("{\"a..b\":1}")).isInstanceOf(IllegalArgumentException.class);
    }
}
