package fr.enseirb.docdb;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/** Le mode {@code serve} démarre et répond sur l'actuator. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DocDbApplicationTest {

    @Autowired
    TestRestTemplate http;

    @Test
    void serveModeExposesHealth() {
        assertThat(http.getForObject("/actuator/health", String.class)).contains("UP");
    }
}
