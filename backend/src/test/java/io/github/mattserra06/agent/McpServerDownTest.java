package io.github.mattserra06.agent;

import io.github.mattserra06.agent.dashboard.DataTools;
import io.github.mattserra06.agent.mcp.McpTools;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/** An MCP server that cannot be reached at startup: the app starts, without its tools. */
@SpringBootTest(properties = {
        "spring.ai.openai.api-key=test",
        "spring.datasource.url=jdbc:h2:mem:mcp-down-test;DB_CLOSE_DELAY=-1",
        "agent.linkup.api-key=",
        "spring.ai.mcp.client.enabled=true",
        "spring.ai.mcp.client.request-timeout=2s",
        // Nothing listens on port 9 of this machine
        "spring.ai.mcp.client.streamable-http.connections.datagouv.url=http://127.0.0.1:9" })
class McpServerDownTest {

    @Autowired
    McpTools mcpTools;

    @Autowired
    DataTools dataTools;

    @Test
    void theAppStartsWithoutTheToolsOfAServerItCannotReach() {
        assertThat(mcpTools.on()).isFalse();
        assertThat(dataTools.names()).isEmpty();
    }
}
