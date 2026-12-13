package io.github.mattserra06.agent;

import java.time.Duration;
import java.util.List;
import java.util.function.Function;

import com.openai.models.responses.ResponseUsage;
import io.github.mattserra06.agent.chat.ChatEvent;
import io.github.mattserra06.agent.chat.ChatService;
import io.github.mattserra06.agent.chat.RunEvent;
import io.github.mattserra06.agent.chat.RunStore;
import io.github.mattserra06.agent.chat.ToolMode;
import io.github.mattserra06.agent.linkup.FakeLinkup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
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

/**
 * A run in code mode: the model gets one tool, writes a program that calls the agent's
 * tools, and the run shows the program, each request it makes and what it returned.
 */
@SpringBootTest(properties = {
        "spring.ai.openai.api-key=test",
        "spring.datasource.url=jdbc:h2:mem:code-mode-test;DB_CLOSE_DELAY=-1",
        "agent.linkup.api-key=" + FakeLinkup.API_KEY })
class CodeModeTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final FakeLinkup linkup = new FakeLinkup();

    @DynamicPropertySource
    static void linkupApi(DynamicPropertyRegistry registry) {
        registry.add("agent.linkup.base-url", linkup::baseUrl);
    }

    @AfterAll
    static void stopServer() {
        linkup.close();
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

    @BeforeEach
    void reset() {
        model.reset();
        linkup.reset();
    }

    @Test
    void theModelGetsOneToolThatDeclaresTheOthersAsFunctions() {
        converse("Bonjour", ToolMode.CODE);

        List<ToolCallback> tools = toolsOf(model.prompts.getLast());
        assertThat(tools).extracting(tool -> tool.getToolDefinition().name()).containsExactly("execute_code");
        assertThat(tools.getFirst().getToolDefinition().description())
                .contains("linkup_search(", "conversation_search(")
                // Nobody asks a program what each of its calls is for
                .doesNotContain("activity");
    }

    @Test
    void classicModeKeepsTheToolsAsTheyAre() {
        converse("Bonjour", ToolMode.CLASSIC);

        assertThat(toolsOf(model.prompts.getLast())).extracting(tool -> tool.getToolDefinition().name())
                .contains("linkup_search", "conversation_search")
                .doesNotContain("execute_code");
    }

    @Test
    void theRunShowsTheProgramItsRequestsAndWhatItReturned() {
        linkup.replies("""
                {"results": [{"type": "text", "name": "Annual Report", "url": "https://www.microsoft.com/ar24",
                              "content": "Revenue was $245.1 billion.", "favicon": ""}]}""");
        String code = """
                const found = await tools.linkup_search({query: 'Microsoft 2024 revenue', depth: 'fast', outputType: 'searchResults'});
                console.log('sources', found.sources.length);
                return {first: found.sources[0].url};""";
        model.repliesWith(runsThenAnswers(code, "245,1 milliards."));

        List<ChatEvent> events = converse("Chiffre d'affaires 2024 de Microsoft ?", ToolMode.CODE);

        assertThat(linkup.call().json().path("q").asString()).isEqualTo("Microsoft 2024 revenue");
        assertThat(events.get(0)).isEqualTo(new ChatEvent.Text("Je calcule."));
        assertThat(events.get(1)).isEqualTo(new ChatEvent.Script("s1", code));
        // The request the program made is shown under it, without a line on what it is for
        assertThat(events.get(2)).isInstanceOfSatisfying(ChatEvent.ToolCall.class, call -> {
            assertThat(call.name()).isEqualTo("linkup_search");
            assertThat(call.activity()).isEmpty();
            assertThat(call.script()).isEqualTo("s1");
        });
        assertThat(events.get(3)).isInstanceOfSatisfying(ChatEvent.ToolResult.class,
                result -> assertThat(result.failed()).isFalse());
        assertThat(events.get(4)).isInstanceOfSatisfying(ChatEvent.ScriptResult.class, result -> {
            assertThat(result.id()).isEqualTo("s1");
            assertThat(result.failed()).isFalse();
            assertThat(JsonMapper.shared().readTree(result.output()).path("first").asString())
                    .isEqualTo("https://www.microsoft.com/ar24");
            assertThat(result.logs()).containsExactly("sources 1");
        });
        assertThat(events.subList(5, events.size())).containsExactly(new ChatEvent.Text("\n\n245,1 milliards."),
                new ChatEvent.Done(false));
        // The model is sent what the program returned, not what the tool answered
        assertThat(toolResult()).contains("https://www.microsoft.com/ar24").doesNotContain("Revenue was");
    }

    @Test
    void aProgramThatFailsIsShownAsFailedAndTheModelIsToldWhy() {
        model.repliesWith(runsThenAnswers("return tools.no_such_tool({});", "Je corrige."));

        List<ChatEvent> events = converse("Essaie", ToolMode.CODE);

        assertThat(events).filteredOn(ChatEvent.ScriptResult.class::isInstance).singleElement()
                .isInstanceOfSatisfying(ChatEvent.ScriptResult.class, result -> {
                    assertThat(result.failed()).isTrue();
                    assertThat(result.output()).isNotBlank();
                });
        assertThat(events).filteredOn(ChatEvent.ToolCall.class::isInstance).isEmpty();
        assertThat(events).last().isEqualTo(new ChatEvent.Done(false));
    }

    @Test
    void theTokensOfEveryCallToTheModelAreAddedUpBeforeTheEnd() {
        model.countsEachCallAs(new DefaultUsage(1000, 50, 1050, ResponseUsage.builder()
                .inputTokens(1000)
                .inputTokensDetails(ResponseUsage.InputTokensDetails.builder().cachedTokens(600).cacheWriteTokens(0).build())
                .outputTokens(50)
                .outputTokensDetails(ResponseUsage.OutputTokensDetails.builder().reasoningTokens(20).build())
                .totalTokens(1050)
                .build(), 600L, null));
        model.repliesWith(runsThenAnswers("return 1 + 1;", "Deux."));

        List<ChatEvent> events = converse("1 + 1 ?", ToolMode.CODE);

        // Two calls: the one that writes the program, the one that answers with its result
        assertThat(events.subList(events.size() - 2, events.size())).containsExactly(
                new ChatEvent.Usage(2, 2000, 1200, 100, 40), new ChatEvent.Done(false));
    }

    @Test
    void aRunWhoseModelSaysNothingOfItsTokensTellsNone() {
        List<ChatEvent> events = converse("Bonjour", ToolMode.CLASSIC);

        assertThat(events).noneMatch(ChatEvent.Usage.class::isInstance);
    }

    /** A model that writes a program, then, given what it returned, answers. */
    private static Function<Prompt, Flux<AssistantMessage>> runsThenAnswers(String code, String answer) {
        return prompt -> {
            if (prompt.getInstructions().getLast() instanceof ToolResponseMessage) {
                return Flux.just(new AssistantMessage(answer));
            }
            String arguments = JsonMapper.shared().writeValueAsString(java.util.Map.of("code", code));
            return Flux.just(new AssistantMessage("Je calcule."), AssistantMessage.builder()
                    .toolCalls(List.of(new AssistantMessage.ToolCall("call_1", "function", "execute_code", arguments)))
                    .build());
        };
    }

    private List<ChatEvent> converse(String message, ToolMode mode) {
        String runId = chatService.start(null, message, null, null, mode).runId();
        return runs.events(runId, 0).map(RunEvent::event).collectList().block(TIMEOUT);
    }

    private String toolResult() {
        ToolResponseMessage message = (ToolResponseMessage) model.prompts.getLast().getInstructions().getLast();
        return message.getResponses().getFirst().responseData();
    }

    private static List<ToolCallback> toolsOf(Prompt prompt) {
        return ((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks();
    }
}
