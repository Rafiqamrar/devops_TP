package fr.enseirb.docdb.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** L'API REST : codes HTTP (201, 400, 404, 409) et corps JSON. */
@SpringBootTest
@AutoConfigureMockMvc
class ApiTest {

    @TempDir
    static Path dataDir;

    @DynamicPropertySource
    static void dataDir(DynamicPropertyRegistry registry) {
        registry.add("docdb.data-dir", () -> dataDir.toString());
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper mapper;

    @Test
    void documentCrud() throws Exception {
        send(post("/collections/crud/docs"), "{\"_id\":\"1\",\"Score\":3,\"OwnerUserId\":41}")
                .andExpect(status().isCreated()).andExpect(jsonPath("$._id").value("1"));
        send(post("/collections/crud/docs"), "{\"_id\":\"1\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("_id déjà présent : 1"));

        mvc.perform(get("/collections/crud/docs/1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.Score").value(3)).andExpect(jsonPath("$._v").value(1));
        mvc.perform(get("/collections/crud/docs/1?explain=true")).andExpect(status().isOk())
                .andExpect(jsonPath("$.doc._id").value("1")).andExpect(jsonPath("$.stats.plan").value("IXSCAN"));

        send(patch("/collections/crud/docs/1"), "{\"Score\":4}").andExpect(status().isOk()).andExpect(jsonPath("$.updated").value(true));
        mvc.perform(get("/collections/crud/docs/1")).andExpect(jsonPath("$.Score").value(4)).andExpect(jsonPath("$._v").value(2));
        send(put("/collections/crud/docs/1"), "{\"Title\":\"new\"}").andExpect(status().isOk());
        mvc.perform(get("/collections/crud/docs/1")).andExpect(jsonPath("$.Title").value("new"));

        mvc.perform(delete("/collections/crud/docs/1")).andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(true));
        mvc.perform(get("/collections/crud/docs/1")).andExpect(status().isNotFound());
        mvc.perform(delete("/collections/crud/docs/1")).andExpect(status().isNotFound());
        send(patch("/collections/crud/docs/ghost"), "{\"a\":1}").andExpect(status().isNotFound());
        mvc.perform(get("/collections/unknown/docs/1")).andExpect(status().isNotFound());
    }

    @Test
    void bulkInsertFindAndExplain() throws Exception {
        StringBuilder docs = new StringBuilder("[");
        for (int i = 0; i < 30; i++) {
            docs.append(i == 0 ? "" : ",").append("{\"_id\":\"").append(i).append("\",\"OwnerUserId\":").append(i % 3)
                    .append(",\"Score\":").append(i).append("}");
        }
        send(post("/collections/bulk/docs"), docs + "]").andExpect(status().isCreated()).andExpect(jsonPath("$.count").value(30));

        JsonNode page = body(send(post("/collections/bulk/find"), "{\"filter\":{\"OwnerUserId\":1},\"limit\":4,\"skip\":2}")
                .andExpect(status().isOk()));
        assertThat(page.get("docs")).hasSize(4);
        assertThat(page.get("hasMore").asBoolean()).isTrue();
        assertThat(page.get("stats").get("plan").asText()).isEqualTo("COLLSCAN");

        send(post("/collections/bulk/indexes"), "{\"field\":\"Score\"}").andExpect(status().isCreated());
        send(post("/collections/bulk/indexes"), "{\"field\":\"Score\"}").andExpect(status().isOk()).andExpect(jsonPath("$.created").value(false));
        send(post("/collections/bulk/find?explain=true"), "{\"filter\":{\"Score\":{\"$gt\":27}}}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.stats.plan").value("IXSCAN"))
                .andExpect(jsonPath("$.stats.index").value("Score")).andExpect(jsonPath("$.docs").doesNotExist());
        send(post("/collections/bulk/find"), "{\"filter\":{\"Score\":{\"$gt\":27}},\"collscan\":true}")
                .andExpect(jsonPath("$.stats.plan").value("COLLSCAN")).andExpect(jsonPath("$.docs.length()").value(2));
        mvc.perform(get("/collections/bulk/docs?limit=10")).andExpect(jsonPath("$.docs.length()").value(10))
                .andExpect(jsonPath("$.hasMore").value(true));

        send(post("/collections/bulk/indexes"), "{\"field\":\"OwnerUserId\",\"unique\":true}").andExpect(status().isConflict());
        mvc.perform(delete("/collections/bulk/indexes/Score")).andExpect(status().isOk());
        mvc.perform(get("/collections/bulk/indexes")).andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void badRequests() throws Exception {
        send(post("/collections/bad/docs"), "not json").andExpect(status().isBadRequest());
        send(post("/collections/bad/docs"), "42").andExpect(status().isBadRequest());
        send(post("/collections/bad/docs"), "{\"a\":1}").andExpect(status().isCreated());
        send(post("/collections/bad/find"), "{\"filter\":{\"a\":{\"$regex\":\"x\"}}}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("opérateur non supporté : $regex"));
        send(post("/collections/bad/find"), "{\"filter\":{\"a\":1},\"hint\":\"nope\"}").andExpect(status().isBadRequest());
        mvc.perform(get("/collections/..%2Fetc/docs/1")).andExpect(status().is4xxClientError());
    }

    @Test
    void collectionsPartitionsAndImport() throws Exception {
        send(post("/collections"), "{\"name\":\"p4\",\"partitioning\":{\"strategy\":\"hash\",\"key\":\"OwnerUserId\",\"partitions\":4}}")
                .andExpect(status().isCreated()).andExpect(jsonPath("$.partitioned").value(true))
                .andExpect(jsonPath("$.strategy").value("hash(OwnerUserId) mod 4"));
        send(post("/collections"), "{\"name\":\"p4\"}").andExpect(status().isConflict());
        send(post("/collections"), "{\"name\":\"plain\"}").andExpect(status().isCreated()).andExpect(jsonPath("$.partitioned").value(false));
        send(post("/collections"), "{\"name\":\"bad\",\"partitioning\":{\"strategy\":\"range\",\"key\":\"d\"}}").andExpect(status().isBadRequest());

        MockMultipartFile file = new MockMultipartFile("file", "posts-sample.xml", MediaType.APPLICATION_XML_VALUE,
                Files.readAllBytes(Path.of(getClass().getResource("/posts-sample.xml").toURI())));
        mvc.perform(multipart("/collections/p4/import").file(file)).andExpect(status().isOk())
                .andExpect(jsonPath("$.rows").value(5));

        JsonNode details = body(mvc.perform(get("/collections/p4")).andExpect(status().isOk()));
        assertThat(details.get("stats").get("liveDocs").asInt()).isEqualTo(5);
        assertThat(details.get("partitions")).isNotEmpty();
        assertThat(details.get("indexes").get(0).get("field").asText()).isEqualTo("_id");
        send(post("/collections/p4/find"), "{\"filter\":{\"OwnerUserId\":41}}")
                .andExpect(jsonPath("$.docs.length()").value(2)).andExpect(jsonPath("$.stats.partitions.length()").value(1));
        mvc.perform(get("/collections/p4/partitions")).andExpect(status().isOk());
        mvc.perform(get("/collections/plain/partitions")).andExpect(status().isBadRequest());

        JsonNode list = body(mvc.perform(get("/collections")).andExpect(status().isOk()));
        assertThat(list.findValuesAsText("name")).contains("p4", "plain");
        mvc.perform(post("/collections/p4/compact")).andExpect(status().isOk());
        mvc.perform(post("/collections/p4/reindex")).andExpect(status().isOk());
        mvc.perform(delete("/collections/p4")).andExpect(status().isOk());
        mvc.perform(get("/collections/p4")).andExpect(status().isNotFound());
        mvc.perform(delete("/collections/p4")).andExpect(status().isNotFound());
    }

    @Test
    void nodeAndCluster() throws Exception {
        mvc.perform(get("/node")).andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("standalone"))
                .andExpect(jsonPath("$.features").isArray());
        mvc.perform(get("/cluster")).andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("standalone"))
                .andExpect(jsonPath("$.nodes[0].self").value(true));
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk());
    }

    private ResultActions send(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request, String json)
            throws Exception {
        return mvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private JsonNode body(ResultActions result) throws Exception {
        return mapper.readTree(result.andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }
}
