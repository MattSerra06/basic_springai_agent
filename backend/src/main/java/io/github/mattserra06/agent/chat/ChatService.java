package io.github.mattserra06.agent.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.github.mattserra06.agent.session.Conversations;
import io.github.mattserra06.agent.session.SessionCompactor;
import io.github.mattserra06.agent.session.SessionView;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.agent.advisors.InterruptAdvisor;
import org.springaicommunity.agent.advisors.TurnInterruptedException;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    private static final String FAILURE_MESSAGE = "L'appel au modèle a échoué. Consultez les logs du backend.";

    /** How much of the arguments and of the answer of a tool call the run keeps to show, in characters. */
    private static final int SHOWN_INPUT = 2_000;

    private static final int SHOWN_OUTPUT = 6_000;

    private static final int SHOWN_SCRIPT = 20_000;

    private final ChatClient chatClient;
    private final Conversations conversations;
    private final ActiveTurns activeTurns;
    private final RunStore runs;
    private final RunOptions runOptions;
    private final SessionCompactor compactor;
    private final AgentTools tools;
    private final CodeMode codeModeAdvisors;

    public ChatService(ChatClient chatClient, Conversations conversations, ActiveTurns activeTurns, RunStore runs,
                       RunOptions runOptions, SessionCompactor compactor, AgentTools tools, CodeMode codeMode) {
        this.tools = tools;
        this.codeModeAdvisors = codeMode;
        this.chatClient = chatClient;
        this.conversations = conversations;
        this.activeTurns = activeTurns;
        this.runs = runs;
        this.runOptions = runOptions;
        this.compactor = compactor;
    }

    /**
     * Accepts a message and answers it in the background: this returns at once, and the
     * reply is read from {@link RunStore#events} under the returned run. The run does
     * not depend on any client staying connected.
     *
     * @param sessionId the conversation to continue, or {@code null} to start one
     * @param model the model that answers, or {@code null} for the default
     * @param reasoningEffort how hard it reasons, or {@code null} for the default
     * @throws org.springframework.web.server.ResponseStatusException 400 for a model or
     * an effort that is not on offer, 404 for an unknown session, 409 when the session is
     * still generating a reply
     */
    public RunStarted start(@Nullable String sessionId, String message, @Nullable String model,
                            @Nullable String reasoningEffort) {
        return start(sessionId, message, model, reasoningEffort, ToolMode.CLASSIC);
    }

    /**
     * As {@link #start(String, String, String, String)}, with the way the model calls its
     * tools: one by one, or from a program it writes (code mode).
     */
    public RunStarted start(@Nullable String sessionId, String message, @Nullable String model,
                            @Nullable String reasoningEffort, ToolMode mode) {
        RunOptions.Selection selection = runOptions.select(model, reasoningEffort);
        SessionView session = (sessionId != null) ? conversations.get(sessionId) : conversations.create(message);
        Turn turn = activeTurns.start(session.id());
        Run run;
        try {
            run = runs.create(session.id(), message);
        }
        catch (RuntimeException ex) {
            activeTurns.finish(session.id(), turn);
            throw ex;
        }
        work(run, turn, selection, mode)
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(event -> {
                }, error -> log.error("Run {} ended without telling its clients", run.id(), error));
        return new RunStarted(run.id(), session);
    }

    /**
     * One turn of the conversation, written to the run's log. The session advisors add
     * the stored history to the prompt and store the new messages.
     * <p>
     * A stop ({@link ActiveTurns#interrupt}) ends the turn in two ways. The model stream
     * is cut at once, which closes the model call, and what was streamed of the reply is
     * stored. And the {@link InterruptAdvisor}, which runs before every model request of
     * the tool-calling loop, refuses the next round, so a turn busy with tools does not
     * go back to the model.
     * <p>
     * Once the reply is complete the turn wraps up: the session is compacted if it has
     * grown too long. The next turn of the session waits for that, so the history never
     * changes under a running turn.
     */
    private Flux<ChatEvent> work(Run run, Turn turn, RunOptions.Selection selection, ToolMode mode) {
        String sessionId = run.sessionId();
        boolean codeMode = mode == ToolMode.CODE;
        // In code mode, the program that is running: the calls it makes are shown under it
        AtomicReference<String> script = new AtomicReference<>();
        AtomicInteger scripts = new AtomicInteger();
        // The tokens of every call to the model, told to the run at its end
        UsageMeter meter = new UsageMeter();
        AgentTools.Listener toolListener = new AgentTools.Listener() {

            @Override
            public void started(String id, String tool, String activity, String input) {
                report(run, new ChatEvent.ToolCall(id, tool, activity, cut(input, SHOWN_INPUT),
                        codeMode ? script.get() : null));
            }

            @Override
            public void finished(String id, String output, boolean failed) {
                report(run, new ChatEvent.ToolResult(id, cut(output, SHOWN_OUTPUT), failed));
            }
        };
        CodeMode.Listener scriptListener = new CodeMode.Listener() {

            @Override
            public String started(String code) {
                String id = "s" + scripts.incrementAndGet();
                script.set(id);
                report(run, new ChatEvent.Script(id, cut(code, SHOWN_SCRIPT)));
                return id;
            }

            @Override
            public void finished(String id, String output, List<String> logs, boolean failed) {
                script.compareAndSet(id, null);
                report(run, new ChatEvent.ScriptResult(id, cut(output, SHOWN_OUTPUT), logs, failed));
            }
        };

        Flux<ChatEvent> reply = Flux.defer(() -> {
            // A stop does not shorten this wait: the previous turn must have settled the
            // history before this one reads it or adds to it
            turn.awaitPrevious();
            if (turn.isInterrupted()) {
                // Stopped before it began: the model is not called, and the message the
                // user sent stays in the conversation
                storeUnansweredMessage(run);
                return Flux.empty();
            }
            ChatClient.ChatClientRequestSpec request = chatClient.prompt()
                    .options(OpenAiResponsesChatOptions.builder()
                            .model(selection.model())
                            .reasoningEffort(selection.reasoningEffort())
                            .reasoningSummary(selection.reasoningSummary()))
                    .user(run.message())
                    // Each tool call is told to the run, and in classic mode says what it
                    // is for: see AgentTools
                    .tools((Object[]) tools.reportingTo(toolListener, !codeMode));
            if (codeMode) {
                // Replaces the tool-calling loop the ChatClient would add: the model gets
                // execute_code, and its programs call the tools above
                request = request.advisors(codeModeAdvisors.advisor(scriptListener));
            }
            return request
                    .advisors(meter)
                    .advisors(SessionAdvisors.session(sessionId))
                    .advisors(InterruptAdvisor.builder().interruptSignal(turn::isInterrupted).build())
                    .stream()
                    .chatClientResponse()
                    .concatMapIterable(chunk -> events(turn, chunk))
                    .doOnComplete(turn::modelFinished)
                    .takeUntilOther(turn.interruption())
                    .onErrorResume(TurnInterruptedException.class, interruptedBetweenRounds -> Flux.empty());
        });

        Flux<ChatEvent> done = Mono.fromSupplier(() -> {
            // A stop that arrives once the model has finished cut nothing
            boolean cutShort = turn.wasCutShort();
            if (cutShort) {
                storeInterruptedReply(sessionId, turn);
            }
            ChatEvent.Usage usage = meter.usage();
            return (usage.modelCalls() > 0) ? List.of(usage, new ChatEvent.Done(cutShort))
                    : List.<ChatEvent>of(new ChatEvent.Done(cutShort));
        }).subscribeOn(Schedulers.boundedElastic()).flatMapIterable(events -> events);

        return Flux.concat(reply, done)
                .onErrorResume(error -> {
                    log.error("Run {} of session {} failed", run.id(), sessionId, error);
                    return Flux.just(new ChatEvent.Failed(FAILURE_MESSAGE));
                })
                .doOnNext(event -> {
                    if (event.endsRun()) {
                        // Before clients learn the run is over: their next message is
                        // then accepted, and its turn waits for this one to wrap up
                        turn.replied();
                    }
                    runs.append(run.id(), event);
                })
                .doFinally(signal -> wrapUp(sessionId, turn));
    }

    /** What a streamed chunk has to show: the model's reasoning, then the reply's text. */
    private static List<ChatEvent> events(Turn turn, ChatClientResponse chunk) {
        String thinking = turn.thinking(chunk);
        String text = turn.accept(chunk);
        List<ChatEvent> events = new ArrayList<>(2);
        if (!thinking.isEmpty()) {
            events.add(new ChatEvent.Thinking(thinking));
        }
        if (!text.isEmpty()) {
            events.add(new ChatEvent.Text(text));
        }
        return events;
    }

    /**
     * Adds to the run's log something that happens beside the reply. A tool reports from
     * its own thread, and may still be running when a stop has ended the run: what it
     * says then is dropped, and never makes the tool fail.
     */
    private void report(Run run, ChatEvent event) {
        try {
            runs.append(run.id(), event);
        }
        catch (RuntimeException ex) {
            log.debug("Run {} no longer takes events: {}", run.id(), ex.getMessage());
        }
    }

    /**
     * What a tool was given or answered, as the user is shown it: the model has all of
     * it, the log of the run only its beginning.
     */
    static String cut(String text, int limit) {
        if (text.length() <= limit) {
            return text;
        }
        return text.substring(0, limit) + "\n… (" + text.length() + " caractères au total)";
    }

    /** Ends the turn on a thread of its own: compaction is a model call. */
    private void wrapUp(String sessionId, Turn turn) {
        turn.replied();
        Schedulers.boundedElastic().schedule(() -> {
            try {
                compactor.compactIfNeeded(sessionId);
            }
            finally {
                activeTurns.finish(sessionId, turn);
            }
        });
    }

    private void storeInterruptedReply(String sessionId, Turn turn) {
        try {
            conversations.saveInterruptedReply(sessionId, turn.roundText(), turn.roundRequestEventId());
        }
        catch (RuntimeException ex) {
            // The session may be gone: deleting a conversation stops its turn first
            log.warn("Could not store the interrupted reply of session {}: {}", sessionId, ex.getMessage());
        }
    }

    private void storeUnansweredMessage(Run run) {
        try {
            conversations.saveUnansweredMessage(run.sessionId(), run.message());
        }
        catch (RuntimeException ex) {
            log.warn("Could not store the unanswered message of session {}: {}", run.sessionId(), ex.getMessage());
        }
    }

    /** What {@link #start} hands back: where to read the reply, and the conversation. */
    public record RunStarted(String runId, SessionView session) {
    }
}
