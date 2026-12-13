package io.github.mattserra06.agent.chat;

import java.util.List;

import io.github.mattserra06.ai.codemode.CodeModeToolCallingAdvisor;
import io.github.mattserra06.ai.codemode.execution.CodeExecutionResult;
import io.github.mattserra06.ai.codemode.execution.CodeExecutor;
import io.github.mattserra06.ai.codemode.execution.ExecutionError;
import io.github.mattserra06.ai.codemode.execution.ExecutionStatus;
import io.github.mattserra06.ai.codemode.graaljs.GraalJsCodeExecutor;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.stereotype.Component;

/**
 * Code mode (<a href="https://github.com/MattSerra06/spring-ai-code-mode">spring-ai-code-mode</a>):
 * instead of the tools, the model gets one tool, {@code execute_code}, and writes a
 * JavaScript program that calls them. The program runs in a GraalJS sandbox in this JVM,
 * and only what it returns goes back to the model.
 * <p>
 * A run in code mode adds {@link #advisor} to its call: it takes the place of the
 * tool-calling advisor the ChatClient would otherwise add, and hands the program the
 * tools of the run. Those still tell the run of every call, so the user sees the program
 * and each request it makes.
 */
@Component
public class CodeMode implements AutoCloseable {

    private final Object lock = new Object();

    /** Shared by every run, and only made on the first one: starting GraalJS takes a moment. */
    private @Nullable GraalJsCodeExecutor sandbox;

    /**
     * The tool-calling advisor of one run in code mode.
     * @param listener told of every program, on the thread that runs it
     */
    Advisor advisor(Listener listener) {
        return CodeModeToolCallingAdvisor.builder()
                .codeExecutor(reportingTo(listener))
                // The session's memory advisor runs inside the loop and keeps the history
                // of every round, as it does for the advisor the ChatClient adds itself
                .conversationHistoryEnabled(false)
                .build();
    }

    private CodeExecutor reportingTo(Listener listener) {
        return request -> {
            String id = listener.started(request.code());
            CodeExecutionResult result = sandbox().execute(request);
            boolean failed = result.status() != ExecutionStatus.SUCCESS;
            listener.finished(id, failed ? failure(result) : returned(result), result.logs(), failed);
            return result;
        };
    }

    private GraalJsCodeExecutor sandbox() {
        synchronized (lock) {
            if (sandbox == null) {
                sandbox = new GraalJsCodeExecutor();
            }
            return sandbox;
        }
    }

    private static String returned(CodeExecutionResult result) {
        return (result.resultJson() != null) ? result.resultJson() : "";
    }

    /** Why a program stopped, as the model was told. */
    static String failure(CodeExecutionResult result) {
        ExecutionError error = result.error();
        if (error == null) {
            Throwable cause = result.abortCause();
            return (cause != null && cause.getMessage() != null) ? cause.getMessage() : "Le programme a été arrêté.";
        }
        String where = (error.line() != null) ? " (ligne " + error.line() + ")" : "";
        return error.kind() + where + " : " + error.message();
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (sandbox != null) {
                sandbox.close();
                sandbox = null;
            }
        }
    }

    /** Hears of the programs of a run. */
    interface Listener {

        /**
         * A program starts.
         * @param code the JavaScript the model wrote
         * @return names the program within the run
         */
        String started(String code);

        /**
         * A program is over.
         * @param output what it returned, as JSON, or why it failed
         * @param logs what it wrote to the console
         * @param failed it did not run to the end
         */
        void finished(String id, String output, List<String> logs, boolean failed);
    }
}
