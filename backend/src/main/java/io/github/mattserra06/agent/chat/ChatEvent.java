package io.github.mattserra06.agent.chat;

import java.util.List;

import org.jspecify.annotations.Nullable;

/**
 * What a run produces, in order: Text, Thinking, ToolCall and ToolResult (and in code
 * mode Script and ScriptResult) as they come, then Usage and Done, or Failed. Text is the reply; the others say what the model is doing while
 * the reply is not there yet, and are not part of it.
 */
public sealed interface ChatEvent {

    /** A piece of the reply. */
    record Text(String text) implements ChatEvent {
    }

    /** A piece of the model's own summary of its reasoning. */
    record Thinking(String text) implements ChatEvent {
    }

    /**
     * The model starts a tool.
     * @param id names the call within the run; its {@link ToolResult} carries the same
     * @param name the name of the tool
     * @param activity what the model says the call is for, in its words; empty when it
     * did not say
     * @param input the arguments of the call, as JSON; cut when very long
     * @param script in code mode, the id of the {@link Script} that made the call;
     * {@code null} when the model called the tool itself
     */
    record ToolCall(String id, String name, String activity, String input, @Nullable String script)
            implements ChatEvent {

        public ToolCall(String id, String name, String activity, String input) {
            this(id, name, activity, input, null);
        }
    }

    /**
     * In code mode, the model starts a program that calls the tools.
     * @param id names the program within the run; its {@link ScriptResult} carries the same
     * @param code the JavaScript the model wrote; cut when very long
     */
    record Script(String id, String code) implements ChatEvent {
    }

    /**
     * A program the model started is over.
     * @param id the id of its {@link Script}
     * @param output what it returned, as JSON, or why it failed; cut when very long
     * @param logs what it wrote to the console, line by line
     * @param failed it did not run to the end: the model was told why, and may try again
     */
    record ScriptResult(String id, String output, List<String> logs, boolean failed) implements ChatEvent {
    }

    /**
     * A tool the model started is over.
     * @param id the id of its {@link ToolCall}
     * @param output what the tool answered, or why it failed; cut when very long
     * @param failed the tool threw: the model was told so, and the run goes on
     */
    record ToolResult(String id, String output, boolean failed) implements ChatEvent {
    }

    /**
     * The tokens the run cost, as the provider counted them, over all its calls to the
     * model (one per round of the tool loop). Sent once, just before {@link Done}.
     * @param modelCalls how many times the model was called
     * @param inputTokens what the model read, prompts and tool results, cached ones included
     * @param cachedTokens of the input tokens, those the provider had in its cache
     * @param outputTokens what the model wrote, its reasoning included
     * @param reasoningTokens of the output tokens, those spent reasoning
     */
    record Usage(int modelCalls, long inputTokens, long cachedTokens, long outputTokens, long reasoningTokens)
            implements ChatEvent {
    }

    /** The run is over; {@code interrupted} when a stop ended it. */
    record Done(boolean interrupted) implements ChatEvent {
    }

    /** The run is over because it failed; {@code message} is safe to show to the user. */
    record Failed(String message) implements ChatEvent {
    }

    /** Whether no event follows this one. */
    default boolean endsRun() {
        return this instanceof Done || this instanceof Failed;
    }
}
