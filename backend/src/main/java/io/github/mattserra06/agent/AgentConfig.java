package io.github.mattserra06.agent;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

import io.github.mattserra06.agent.chat.AgentTools;
import io.github.mattserra06.agent.dashboard.DashboardProperties;
import io.github.mattserra06.agent.dashboard.DataTools;
import io.github.mattserra06.agent.linkup.LinkupClient;
import io.github.mattserra06.agent.linkup.LinkupProperties;
import io.github.mattserra06.agent.linkup.LinkupResearchTools;
import io.github.mattserra06.agent.linkup.LinkupTools;
import io.github.mattserra06.agent.mcp.McpProperties;
import io.github.mattserra06.agent.mcp.McpTools;
import io.github.mattserra06.agent.openui.OpenUiProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.mcp.SyncMcpToolCallbackProvider;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.session.tool.SessionRecallTools;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AgentConfig {

    private static final Logger log = LoggerFactory.getLogger(AgentConfig.class);

    /**
     * The agent's ChatClient. Every call runs on a session: the session advisors prepend
     * the stored history to the prompt and store the new messages, and
     * {@code conversation_search} lets the model find messages a compaction took out of
     * its context. Compaction itself runs between turns, see
     * {@link io.github.mattserra06.agent.session.SessionCompactor}.
     * <p>
     * With a Linkup API key the model also gets the web tools, and the system prompt
     * says so; without one the agent simply runs without them. The same goes for the
     * data.gouv.fr tools, when their server could be reached at startup.
     * <p>
     * With the generated interface on, the system prompt ends with the OpenUI prompt:
     * the model then writes its replies as component calls, which the frontend draws.
     * Nothing else changes: a reply is still text, streamed through the same events.
     */
    @Bean
    ChatClient agentChatClient(ChatClient.Builder builder, SessionService sessionService,
                               AgentProperties properties, LinkupProperties linkup, OpenUiProperties openUi,
                               DashboardProperties dashboards, DataTools dataTools,
                               McpProperties mcp, McpTools mcpTools) {
        String systemPrompt = properties.systemPrompt();
        if (linkup.hasApiKey()) {
            systemPrompt = systemPrompt.strip() + "\n" + linkup.instructions().strip();
        }
        if (mcpTools.on()) {
            systemPrompt = systemPrompt.strip() + "\n" + mcp.instructions().strip();
        }
        if (openUi.enabled()) {
            systemPrompt = systemPrompt.strip() + "\n\n" + openUi.instructions();
            log.info("Generated interface is on: replies are written in OpenUI Lang");
            if (!dataTools.names().isEmpty()) {
                // Which tools an interface may bind to depends on what is plugged in here
                systemPrompt = systemPrompt.strip() + "\n\n" + dashboards.instructions(dataTools.names());
            }
        }
        else {
            log.info("Generated interface is off: replies are plain text");
        }
        return builder
                .defaultSystem(systemPrompt)
                .defaultOptions(OpenAiChatOptions.builder()
                        .parallelToolCalls(true))
                .defaultAdvisors(SessionAdvisors.builder(sessionService).sessionIdInToolContext(true).build())
                .build();
    }

    /**
     * The tools of the MCP servers listed under {@code spring.ai.mcp.client} in
     * application.yaml (data.gouv.fr), learnt once at startup; none when the client is
     * turned off or a server cannot be reached.
     */
    @Bean
    McpTools mcpTools(ObjectProvider<SyncMcpToolCallbackProvider> mcpToolCallbacks, McpProperties properties) {
        return McpTools.of(mcpToolCallbacks.getIfAvailable(), properties.maxResultChars());
    }

    /**
     * The tools an interface drawn in the browser may call by itself, to load and reload
     * its data; a dashboard is bound to them. They are the MCP ones (data.gouv.fr):
     * read-only and free. Only add here tools that are both.
     */
    @Bean
    DataTools dataTools(DashboardProperties dashboards, McpTools mcp) {
        return new DataTools(mcp.forInterfaces(), dashboards.cache(), dashboards.maxResultChars(),
                Clock.systemUTC());
    }

    /**
     * The tools of the agent. They are not set on the ChatClient: each run hands them to
     * the model itself, so that it hears what every call is for (see {@link AgentTools}).
     */
    @Bean
    AgentTools agentTools(SessionService sessionService, LinkupProperties linkup, McpTools mcp) {
        List<Object> tools = new ArrayList<>();
        tools.add(SessionRecallTools.builder(sessionService).build());
        tools.addAll(mcp.forModel());
        if (linkup.hasApiKey()) {
            LinkupClient client = new LinkupClient(linkup);
            tools.add(new LinkupTools(client, linkup, Clock.systemDefaultZone()));
            if (linkup.research().enabled()) {
                tools.add(new LinkupResearchTools(client, linkup));
            }
            log.info("Web tools are on: Linkup search and fetch{}", linkup.research().enabled() ? ", research" : "");
        }
        else {
            log.info("Web tools are off: no Linkup API key (LINKUP_API_KEY)");
        }
        return new AgentTools(tools);
    }
}
