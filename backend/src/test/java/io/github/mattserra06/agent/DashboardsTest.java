package io.github.mattserra06.agent;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import io.github.mattserra06.agent.chat.ChatService;
import io.github.mattserra06.agent.chat.RunEvent;
import io.github.mattserra06.agent.chat.RunStore;
import io.github.mattserra06.agent.dashboard.DataTools;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * What a dashboard asks of the backend, over HTTP: the whole backend, with a scripted
 * model and a data tool of the test's own in place of a real data source.
 */
@SpringBootTest(properties = {
        "spring.ai.openai.api-key=test",
        "spring.datasource.url=jdbc:h2:mem:dashboards-test;DB_CLOSE_DELAY=-1",
        "agent.linkup.api-key=" })
@AutoConfigureMockMvc
class DashboardsTest {

    /** What the data tool was asked, in order; it fails for the port NOPE. */
    static final List<String> asked = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class DataSourceConfig {

        @Bean
        @Primary
        StubChatModel stubChatModel() {
            return new StubChatModel();
        }

        @Bean
        @Primary
        DataTools tides() {
            ToolCallback tool = new ToolCallback() {

                @Override
                public ToolDefinition getToolDefinition() {
                    return ToolDefinition.builder()
                            .name("get_tides")
                            .description("The tides of a port.")
                            .inputSchema("{\"type\":\"object\",\"properties\":{\"port\":{\"type\":\"string\"}}}")
                            .build();
                }

                @Override
                public String call(String toolInput) {
                    asked.add(toolInput);
                    if (toolInput.contains("NOPE")) {
                        throw new IllegalStateException("Unknown port NOPE");
                    }
                    if (toolInput.contains("LONG")) {
                        return "{\"history\":\"" + "x".repeat(2000) + "\"}";
                    }
                    return "[{\"type\":\"text\",\"text\":\"{\\\"port\\\":\\\"Brest\\\",\\\"height\\\":4.2}\"}]";
                }
            };
            return new DataTools(List.of(tool), Duration.ofSeconds(30), 1000, Clock.systemUTC());
        }
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    ChatService chatService;

    @Autowired
    RunStore runs;

    @Autowired
    StubChatModel model;

    @BeforeEach
    void reset() {
        asked.clear();
        model.reset();
    }

    @Test
    void theModelIsToldWhichToolsAnInterfaceMayQuery() {
        String runId = chatService.start(null, "Bonjour", null, null).runId();
        runs.events(runId, 0).map(RunEvent::event).collectList().block(Duration.ofSeconds(10));

        assertThat(model.prompts.getLast().getInstructions().stream()
                .filter(message -> message.getMessageType() == MessageType.SYSTEM)
                .map(Message::getText))
                .singleElement().asString()
                .contains("Data tools an interface can call by itself, with Query: get_tides.");
    }

    @Test
    void anInterfaceIsToldTheDataToolsAndNoOther() throws Exception {
        mockMvc.perform(get("/api/tools"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].name").value("get_tides"))
                .andExpect(jsonPath("$[0].description").value("The tides of a port."))
                .andExpect(jsonPath("$[0].inputSchema.properties.port.type").value("string"));
    }

    @Test
    void anInterfaceCallsADataToolAndGetsItsJson() throws Exception {
        mockMvc.perform(post("/api/tools/get_tides").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"port\":\"Brest\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.port").value("Brest"))
                .andExpect(jsonPath("$.data.height").value(4.2));

        assertThat(asked).containsExactly("{\"port\":\"Brest\"}");
    }

    @Test
    void theSameQuestionAMomentLaterIsNotAskedAgain() throws Exception {
        for (int panel = 0; panel < 3; panel++) {
            mockMvc.perform(post("/api/tools/get_tides").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"port\":\"Saint-Malo\"}"))
                    .andExpect(status().isOk());
        }

        assertThat(asked).hasSize(1);
    }

    @Test
    void aToolThatFailsIsABadGatewayThatSaysWhy() throws Exception {
        mockMvc.perform(post("/api/tools/get_tides").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"port\":\"NOPE\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("Unknown port NOPE"));
    }

    @Test
    void anAnswerTooLongToLoadIsAFailureRatherThanHalfADocument() throws Exception {
        mockMvc.perform(post("/api/tools/get_tides").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"port\":\"LONG\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value(containsString("Ask for less")));
    }

    @Test
    void aToolThatIsNotADataToolCannotBeCalled() throws Exception {
        for (String tool : new String[] { "conversation_search", "linkup_search", "nope" }) {
            mockMvc.perform(post("/api/tools/" + tool).contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isNotFound());
        }
        assertThat(asked).isEmpty();
    }

    @Test
    void argumentsThatAreNotAnObjectAreRefused() throws Exception {
        mockMvc.perform(post("/api/tools/get_tides").contentType(MediaType.APPLICATION_JSON)
                        .content("[\"Brest\"]"))
                .andExpect(status().isBadRequest());
        assertThat(asked).isEmpty();
    }

    @Test
    void aDashboardIsKeptListedOpenedAndForgotten() throws Exception {
        String program = "root = Stack([tide])\ntide = Query(\"get_tides\", {port: \"Brest\"}, {})";
        String kept = mockMvc.perform(post("/api/dashboards").contentType(MediaType.APPLICATION_JSON)
                        .content(JsonMapper.shared().writeValueAsString(Map.of("title", "Marées", "program", program))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.title").value("Marées"))
                .andExpect(jsonPath("$.program").value(program))
                .andExpect(jsonPath("$.createdAt").isString())
                .andReturn().getResponse().getContentAsString();
        JsonNode dashboard = JsonMapper.shared().readTree(kept);
        String id = dashboard.path("id").asString();

        mockMvc.perform(get("/api/dashboards"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(id))
                .andExpect(jsonPath("$[0].title").value("Marées"))
                .andExpect(jsonPath("$[0].program").doesNotExist());
        mockMvc.perform(get("/api/dashboards/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.program").value(program));

        mockMvc.perform(delete("/api/dashboards/" + id)).andExpect(status().isNoContent());
        mockMvc.perform(get("/api/dashboards/" + id)).andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/dashboards/" + id)).andExpect(status().isNotFound());
    }

    @Test
    void aDashboardWithoutATitleOrAProgramIsRefused() throws Exception {
        mockMvc.perform(post("/api/dashboards").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\" \",\"program\":\"root = Stack([])\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/dashboards").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Marées\"}"))
                .andExpect(status().isBadRequest());
    }
}
