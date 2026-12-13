package io.github.mattserra06.agent.mcp;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * How the agent uses the tools of the MCP servers, under {@code agent.mcp} in
 * application.yaml. The servers themselves are listed under
 * {@code spring.ai.mcp.client}.
 *
 * @param maxResultChars how much text one tool result may carry to the model; a longer
 * one is cut there
 * @param instructions added to the system prompt when the servers gave tools
 */
@Validated
@ConfigurationProperties("agent.mcp")
public record McpProperties(@Positive int maxResultChars, @NotBlank String instructions) {
}
