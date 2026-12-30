package com.springclaw.service.ai;

import com.openai.errors.OpenAIException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIInvalidDataException;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 包住真正的 {@link ChatModel},补上 SDK 与 Spring AI 2.1.1 都不做的两件事:
 * 流式输出在收到结束原因之前断开时以 {@link ModelStreamTruncatedException} 结束(框架当作正常结束);
 * SDK 的 IO 类错误只有一句固定文案,换成带最底层 cause 的 {@link ModelCallException}。
 */
final class GuardedChatModel implements ChatModel {

    private final ChatModel delegate;

    GuardedChatModel(ChatModel delegate) {
        this.delegate = delegate;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        try {
            return delegate.call(prompt);
        } catch (OpenAIException error) {
            throw withRootCause(error);
        }
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        return Flux.defer(() -> {
            AtomicBoolean finishReasonSeen = new AtomicBoolean(false);
            return delegate.stream(prompt)
                    .doOnNext(response -> {
                        if (hasFinishReason(response)) {
                            finishReasonSeen.set(true);
                        }
                    })
                    .onErrorMap(OpenAIException.class, GuardedChatModel::withRootCause)
                    .concatWith(Flux.defer(() -> finishReasonSeen.get()
                            ? Flux.empty()
                            : Flux.error(new ModelStreamTruncatedException())));
        });
    }

    @Override
    public ChatOptions getOptions() {
        return delegate.getOptions();
    }

    private static boolean hasFinishReason(ChatResponse response) {
        return response.getResults().stream()
                .anyMatch(generation -> generation.getMetadata().getFinishReason() != null);
    }

    private static RuntimeException withRootCause(OpenAIException error) {
        if (!(error instanceof OpenAIIoException || error instanceof OpenAIInvalidDataException)
                || error.getCause() == null) {
            return error;
        }
        Throwable root = error;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return new ModelCallException(
                error.getMessage() + " (" + root.getClass().getSimpleName() + ": " + root.getMessage() + ")", error);
    }
}
