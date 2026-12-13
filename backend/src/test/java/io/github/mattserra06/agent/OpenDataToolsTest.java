package io.github.mattserra06.agent;

import java.time.Duration;
import java.util.List;

import io.github.mattserra06.agent.chat.ChatEvent;
import io.github.mattserra06.agent.chat.ChatService;
import io.github.mattserra06.agent.chat.RunEvent;
import io.github.mattserra06.agent.chat.RunStore;
import io.github.mattserra06.agent.dashboard.DataTools;
import io.github.mattserra06.agent.mcp.McpTools;
import io.github.mattserra06.agent.mcp.FakeDataGouv;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The agent with the data.gouv.fr tools: the whole backend with a scripted model, and a
 * local MCP server in place of data.gouv.fr's.
 */
@SpringBootTest(properties = {
        "spring.ai.openai.api-key=test",
        "spring.datasource.url=jdbc:h2:mem:open-data-test;DB_CLOSE_DELAY=-1",
        "agent.linkup.api-key=",
        "spring.ai.mcp.client.enabled=true",
        "spring.ai.mcp.client.streamable-http.connections.datagouv.endpoint=/mcp" })
class OpenDataToolsTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private static final FakeDataGouv datagouv = new FakeDataGouv();

    @DynamicPropertySource
    static void dataGouvServer(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.mcp.client.streamable-http.connections.datagouv.url", datagouv::baseUrl);
    }

    @AfterAll
    static void stopServer() {
        datagouv.close();
    }

    @TestConfiguration
    static class StubModelConfig {

        @Bean
        @Primary
        StubChatModel stubChatModel() {
            return new StubChatModel();
        }
    }

    @Autowired
    ChatService chatService;

    @Autowired
    RunStore runs;

    @Autowired
    StubChatModel model;

    @Autowired
    DataTools dataTools;

    @BeforeEach
    void reset() {
        model.reset();
        datagouv.reset();
    }

    @Test
    void theModelIsGivenTheOpenDataToolsAndToldAboutThem() {
        converse("Bonjour");

        Prompt prompt = model.prompts.getLast();
        assertThat(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks())
                .extracting(tool -> tool.getToolDefinition().name())
                .containsExactlyInAnyOrder("conversation_search", "search_datasets", "query_resource_data");
        assertThat(prompt.getInstructions().stream()
                .filter(message -> message.getMessageType() == MessageType.SYSTEM)
                .map(Message::getText))
                .singleElement().asString().contains("data.gouv.fr")
                // An interface may load its data through the same tools, and the model is told which
                .contains("Data tools an interface can call by itself, with Query: "
                        + "search_datasets, query_resource_data.");
    }

    @Test
    void aSearchTheModelAsksForComesFromTheServerAndIsToldToTheRun() {
        datagouv.answers("{\"data\":[{\"title\":\"Population légale 2023\"}]}");
        model.repliesWith(prompt -> {
            if (prompt.getInstructions().getLast() instanceof ToolResponseMessage) {
                return Flux.just(new AssistantMessage("Trouvé."));
            }
            return Flux.just(AssistantMessage.builder()
                    .toolCalls(List.of(new AssistantMessage.ToolCall("call_1", "function", "search_datasets",
                            "{\"query\":\"population\",\"activity\":\"Je cherche les jeux de données\"}")))
                    .build());
        });

        List<ChatEvent> events = converse("Population ?");

        // What the call is for is the agent's business: the server only gets the query
        assertThat(datagouv.toolCalls()).last().satisfies(call -> assertThat(call.params().path("arguments"))
                .isEqualTo(JsonMapper.shared().readTree("{\"query\":\"population\"}")));
        assertThat(events.get(0)).isEqualTo(new ChatEvent.ToolCall("1", "search_datasets",
                "Je cherche les jeux de données", "{\"query\":\"population\"}"));
        assertThat(events.get(1)).isInstanceOfSatisfying(ChatEvent.ToolResult.class, result -> {
            assertThat(result.output()).contains("Population légale 2023");
            assertThat(result.failed()).isFalse();
        });
        assertThat(events).last().isEqualTo(new ChatEvent.Done(false));
    }

    @Test
    void aRefusalOfTheServerIsToldToTheModelInItsOwnWords() {
        datagouv.refuses("Resource not found");
        model.repliesWith(prompt -> {
            if (prompt.getInstructions().getLast() instanceof ToolResponseMessage) {
                return Flux.just(new AssistantMessage("Introuvable."));
            }
            return Flux.just(AssistantMessage.builder()
                    .toolCalls(List.of(new AssistantMessage.ToolCall("call_1", "function", "query_resource_data",
                            "{\"query\":\"x\"}")))
                    .build());
        });

        List<ChatEvent> events = converse("Lis la ressource x");

        ToolResponseMessage sent = (ToolResponseMessage) model.prompts.getLast().getInstructions().getLast();
        assertThat(sent.getResponses().getFirst().responseData())
                .startsWith(McpTools.FAILURE)
                .contains("Resource not found")
                .doesNotContain("TextContent[");
        assertThat(events).last().isEqualTo(new ChatEvent.Done(false));
    }

    @Test
    void anInterfaceGetsTheJsonOfTheToolAndTheServersWordsWhenItFails() {
        datagouv.answers("{\"data\":[{\"title\":\"Budget\"}]}");
        assertThat(dataTools.call("search_datasets", JsonMapper.shared().readTree("{\"query\":\"budget\"}"))
                .path("data").path(0).path("title").asString()).isEqualTo("Budget");

        datagouv.refuses("Resource not found");
        assertThatThrownBy(() -> dataTools.call("query_resource_data",
                JsonMapper.shared().readTree("{\"query\":\"nope\"}")))
                .hasMessageContaining("Resource not found")
                .hasMessageNotContaining("TextContent[");
    }

    private List<ChatEvent> converse(String message) {
        String runId = chatService.start(null, message, null, null).runId();
        return runs.events(runId, 0).map(RunEvent::event).collectList().block(TIMEOUT);
    }
}
