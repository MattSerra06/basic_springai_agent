package io.github.mattserra06.agent;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Function;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions;
import reactor.core.publisher.Flux;

/**
 * A scripted model: streams what the test tells it to, answers summary requests with
 * {@code SUMMARY n}, and remembers every prompt it was sent.
 */
public class StubChatModel implements ChatModel {

    /** The prompts of the streamed (conversation) calls. */
    public final List<Prompt> prompts = new CopyOnWriteArrayList<>();

    /** The prompts of the blocking calls: the summarizer's. */
    public final List<Prompt> summaryPrompts = new CopyOnWriteArrayList<>();

    private volatile Function<Prompt, Flux<AssistantMessage>> script;

    private volatile Duration summaryDuration;

    private volatile Usage usage;

    private volatile CountDownLatch summaryGate;

    public StubChatModel() {
        reset();
    }

    public void reset() {
        prompts.clear();
        summaryPrompts.clear();
        summaryDuration = Duration.ZERO;
        usage = null;
        releaseSummaries();
        repliesWith("OK");
    }

    /** Every turn streams these chunks. */
    public void repliesWith(String... chunks) {
        script = prompt -> Flux.fromArray(chunks).map(AssistantMessage::new);
    }

    /** Every turn streams these chunks, one per interval. */
    public void repliesSlowlyWith(Duration interval, String... chunks) {
        script = prompt -> Flux.fromArray(chunks).delayElements(interval).map(AssistantMessage::new);
    }

    public void repliesWith(Function<Prompt, Flux<AssistantMessage>> script) {
        this.script = script;
    }

    /**
     * The options of the model it stands in for, so that the ChatClient runs its
     * tool-calling loop and takes the per-run model and reasoning effort.
     */
    @Override
    public ChatOptions getOptions() {
        return OpenAiResponsesChatOptions.builder().build();
    }

    /** Every summary takes this long to write. */
    public void summarizesIn(Duration duration) {
        summaryDuration = duration;
    }

    /** Summaries are not written until {@link #releaseSummaries()}. */
    public void holdSummaries() {
        summaryGate = new CountDownLatch(1);
    }

    public void releaseSummaries() {
        CountDownLatch gate = summaryGate;
        summaryGate = new CountDownLatch(0);
        if (gate != null) {
            gate.countDown();
        }
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        summaryPrompts.add(prompt);
        try {
            summaryGate.await();
            Thread.sleep(summaryDuration);
        }
        catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        return new ChatResponse(List.of(new Generation(new AssistantMessage("SUMMARY " + summaryPrompts.size()))));
    }

    /**
     * Every streamed call ends with a chunk that carries this usage, as the provider's
     * last chunk does; none when null.
     */
    public void countsEachCallAs(Usage usage) {
        this.usage = usage;
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        prompts.add(prompt);
        Flux<ChatResponse> chunks = script.apply(prompt)
                .map(message -> new ChatResponse(List.of(new Generation(message))));
        Usage counted = usage;
        if (counted == null) {
            return chunks;
        }
        return chunks.concatWithValues(new ChatResponse(List.of(new Generation(new AssistantMessage(""))),
                ChatResponseMetadata.builder().usage(counted).build()));
    }
}
