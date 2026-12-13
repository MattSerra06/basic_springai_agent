package io.github.mattserra06.agent.chat;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.openai.models.responses.ResponseUsage;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.core.Ordered;
import reactor.core.publisher.Flux;

/**
 * Counts the tokens of one run. It is the last advisor before the model, inside the
 * tool-calling loop, which goes down the rest of the chain again for every round: it
 * sees every call to the model, and adds up the usage the provider gives at the end of
 * each. One meter per run.
 */
final class UsageMeter implements CallAdvisor, StreamAdvisor {

    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicLong input = new AtomicLong();
    private final AtomicLong cached = new AtomicLong();
    private final AtomicLong output = new AtomicLong();
    private final AtomicLong reasoning = new AtomicLong();

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        ChatClientResponse response = chain.nextCall(request);
        count(response);
        return response;
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        // The usage of a streamed call comes once, on its last chunk
        return chain.nextStream(request).doOnNext(this::count);
    }

    /** What was counted so far. */
    ChatEvent.Usage usage() {
        return new ChatEvent.Usage(calls.get(), input.get(), cached.get(), output.get(), reasoning.get());
    }

    private void count(@Nullable ChatClientResponse response) {
        Usage usage = (response != null && response.chatResponse() != null)
                ? response.chatResponse().getMetadata().getUsage()
                : null;
        if (usage == null || usage.getTotalTokens() == null || usage.getTotalTokens() <= 0) {
            return;
        }
        calls.incrementAndGet();
        input.addAndGet(orZero(usage.getPromptTokens()));
        output.addAndGet(orZero(usage.getCompletionTokens()));
        cached.addAndGet(orZero(usage.getCacheReadInputTokens()));
        // The portable usage has no field for them: only the provider's own object does
        if (usage.getNativeUsage() instanceof ResponseUsage responses) {
            reasoning.addAndGet(responses.outputTokensDetails().reasoningTokens());
        }
    }

    private static long orZero(@Nullable Number count) {
        return (count != null) ? count.longValue() : 0;
    }

    @Override
    public String getName() {
        return "UsageMeter";
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE - 1;
    }
}
