package io.github.mattserra06.agent.dashboard;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Function;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DataToolsTest {

    private final List<String> asked = new ArrayList<>();

    private final Now now = new Now();

    @Test
    void tellsAnInterfaceTheToolsItMayCall() {
        DataTools tools = tools(input -> "{}");

        assertThat(tools.names()).containsExactly("get_tides");
        assertThat(tools.specs()).singleElement().satisfies(spec -> {
            assertThat(spec.name()).isEqualTo("get_tides");
            assertThat(spec.description()).isEqualTo("The tides of a port.");
            assertThat(spec.inputSchema().path("properties").propertyNames()).containsExactly("port");
        });
    }

    @Test
    void givesTheJsonOfAnMcpToolRatherThanItsEnvelope() {
        DataTools tools = tools(input -> """
                [{"type":"text","text":"{\\"port\\":\\"Brest\\",\\"height\\":4.2}"}]""");

        JsonNode data = tools.call("get_tides", json("{\"port\":\"Brest\"}"));

        assertThat(data).isEqualTo(json("{\"port\":\"Brest\",\"height\":4.2}"));
        assertThat(asked).containsExactly("{\"port\":\"Brest\"}");
    }

    @Test
    void givesSeveralContentsAsAListAndATextThatIsNotJsonAsAString() {
        DataTools tools = tools(input -> input.contains("MANY") ? """
                [{"type":"text","text":"[1,2]"},{"type":"text","text":"closed today"}]""" : "No tide yet");

        assertThat(tools.call("get_tides", json("{\"port\":\"MANY\"}"))).isEqualTo(json("[[1,2],\"closed today\"]"));
        assertThat(tools.call("get_tides", json("{\"port\":\"NONE\"}")).asString()).isEqualTo("No tide yet");
    }

    @Test
    void givesAgainTheAnswerOfAMomentAgoThenAsksAnew() {
        DataTools tools = tools(input -> "{\"asked\":" + asked.size() + "}");
        JsonNode brest = json("{\"port\":\"Brest\"}");

        JsonNode first = tools.call("get_tides", brest);
        now.passes(Duration.ofSeconds(29));
        JsonNode again = tools.call("get_tides", brest);
        // Another question is another answer
        JsonNode other = tools.call("get_tides", json("{\"port\":\"Saint-Malo\"}"));
        now.passes(Duration.ofSeconds(2));
        JsonNode later = tools.call("get_tides", brest);

        assertThat(again).isEqualTo(first).isEqualTo(json("{\"asked\":1}"));
        assertThat(other).isEqualTo(json("{\"asked\":2}"));
        assertThat(later).isEqualTo(json("{\"asked\":3}"));
    }

    @Test
    void aToolThatThrowsFailsWithItsMessageAndIsNotKept() {
        DataTools tools = tools(input -> {
            if (asked.size() == 1) {
                throw new IllegalStateException("no credits left");
            }
            return "{\"height\":1}";
        });
        JsonNode brest = json("{\"port\":\"Brest\"}");

        assertThatThrownBy(() -> tools.call("get_tides", brest))
                .isInstanceOf(DataTools.ToolFailedException.class).hasMessage("no credits left");
        assertThat(tools.call("get_tides", brest)).isEqualTo(json("{\"height\":1}"));
    }

    @Test
    void anAnswerTooLongToLoadIsAFailureRatherThanHalfADocument() {
        DataTools tools = tools(input -> "{\"history\":\"" + "x".repeat(2000) + "\"}");

        assertThatThrownBy(() -> tools.call("get_tides", json("{\"port\":\"Brest\"}")))
                .isInstanceOf(DataTools.ToolFailedException.class).hasMessageContaining("Ask for less");
    }

    @Test
    void refusesAToolItDoesNotHave() {
        DataTools tools = tools(input -> "{}");

        assertThatThrownBy(() -> tools.call("linkup_search", json("{}"))).isInstanceOf(NoSuchElementException.class);
        assertThat(asked).isEmpty();
    }

    private DataTools tools(Function<String, String> answer) {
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
                return answer.apply(toolInput);
            }
        };
        return new DataTools(List.of(tool), Duration.ofSeconds(30), 1000, now);
    }

    private static JsonNode json(String text) {
        return JsonMapper.shared().readTree(text);
    }

    /** A clock the test moves. */
    private static final class Now extends Clock {

        private Instant instant = Instant.parse("2026-01-01T00:00:00Z");

        void passes(Duration time) {
            instant = instant.plus(time);
        }

        @Override
        public Instant instant() {
            return instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
