package io.github.mattserra06.agent.mcp;

import java.util.List;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

/**
 * The tools of the MCP servers listed under {@code spring.ai.mcp.client} (the
 * data.gouv.fr one), as Spring AI's MCP client gives them, named and described as the
 * servers do.
 * <p>
 * They are learnt once, when the application starts. A server that cannot be reached
 * then leaves the agent without its tools: the application starts all the same.
 * <p>
 * A call that fails, whether the server refuses it or cannot be reached, is said in the
 * server's own words: to the model as the result of the tool, so that the run goes on,
 * and to an interface as its failure.
 */
public final class McpTools {

    private static final Logger log = LoggerFactory.getLogger(McpTools.class);

    /** How the result of a call that failed starts, for the model. */
    public static final String FAILURE = "MCP tool error: ";

    private final List<ToolCallback> tools;
    private final int maxResultChars;

    private McpTools(List<ToolCallback> tools, int maxResultChars) {
        this.tools = List.copyOf(tools);
        this.maxResultChars = maxResultChars;
    }

    /**
     * Asks the servers for their tools. Never throws.
     * @param provider the MCP client's tools; {@code null} when the client is turned off
     */
    public static McpTools of(@Nullable ToolCallbackProvider provider, int maxResultChars) {
        if (provider == null) {
            log.info("MCP tools are off: spring.ai.mcp.client.enabled is false");
            return new McpTools(List.of(), maxResultChars);
        }
        try {
            List<ToolCallback> tools = List.of(provider.getToolCallbacks());
            log.info("MCP tools are on: {}", tools.stream().map(tool -> tool.getToolDefinition().name()).toList());
            return new McpTools(tools, maxResultChars);
        }
        catch (RuntimeException ex) {
            log.warn("MCP tools are off: a server could not be used ({})", describe(ex));
            return new McpTools(List.of(), maxResultChars);
        }
    }

    public boolean on() {
        return !tools.isEmpty();
    }

    /** The tools to give to the model: a failure is their result, a very long result is cut. */
    public List<ToolCallback> forModel() {
        return tools.stream().map(tool -> (ToolCallback) new ForModel(tool, maxResultChars)).toList();
    }

    /**
     * The same tools for an interface that loads its data by itself, through
     * {@link io.github.mattserra06.agent.dashboard.DataTools}: a result comes whole, and
     * a failure is thrown in the server's words.
     */
    public List<ToolCallback> forInterfaces() {
        return tools.stream().map(tool -> (ToolCallback) new ForInterface(tool)).toList();
    }

    /** An exception and what caused it, on one line. */
    private static String describe(Throwable failure) {
        StringBuilder text = new StringBuilder();
        for (Throwable cause = failure; cause != null && text.length() < 400; cause = cause.getCause()) {
            String message = (cause.getMessage() != null) ? cause.getMessage() : cause.getClass().getSimpleName();
            if (text.indexOf(message) < 0) {
                text.append(text.isEmpty() ? "" : ": ").append(message);
            }
        }
        return text.toString();
    }

    /** How the MCP client prints a text a tool answered, inside the message of a failure. */
    private static final Pattern PRINTED_TEXT = Pattern.compile("TextContent\\[annotations=.*?, text=(.*?), meta=.*?]",
            Pattern.DOTALL);

    /**
     * Why a call failed, in the words of the server. The MCP client reports a refusal with
     * the content of the answer printed as Java objects: only the words of the tool are
     * worth reading.
     */
    static String said(Throwable failure) {
        String described = describe(failure);
        List<String> texts = PRINTED_TEXT.matcher(described).results().map(match -> match.group(1).strip()).toList();
        return texts.isEmpty() ? described : String.join(" ", texts);
    }

    private record ForModel(ToolCallback tool, int maxResultChars) implements ToolCallback {

        @Override
        public ToolDefinition getToolDefinition() {
            return tool.getToolDefinition();
        }

        @Override
        public ToolMetadata getToolMetadata() {
            return tool.getToolMetadata();
        }

        @Override
        public String call(String toolInput) {
            return call(toolInput, null);
        }

        @Override
        public String call(String toolInput, @Nullable ToolContext toolContext) {
            try {
                String result = tool.call(toolInput, toolContext);
                if (result != null && result.length() > maxResultChars) {
                    return result.substring(0, maxResultChars) + "\n[Cut: the result has " + result.length()
                            + " characters. Ask for less: a smaller page, then the next ones.]";
                }
                return result;
            }
            catch (RuntimeException ex) {
                String failure = said(ex);
                log.warn("MCP tool {} failed: {}", tool.getToolDefinition().name(), failure);
                return FAILURE + failure;
            }
        }
    }

    private record ForInterface(ToolCallback tool) implements ToolCallback {

        @Override
        public ToolDefinition getToolDefinition() {
            return tool.getToolDefinition();
        }

        @Override
        public ToolMetadata getToolMetadata() {
            return tool.getToolMetadata();
        }

        @Override
        public String call(String toolInput) {
            return call(toolInput, null);
        }

        @Override
        public String call(String toolInput, @Nullable ToolContext toolContext) {
            try {
                return tool.call(toolInput, toolContext);
            }
            catch (RuntimeException ex) {
                throw new IllegalStateException(said(ex), ex);
            }
        }
    }
}
