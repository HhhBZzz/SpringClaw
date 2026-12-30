package com.springclaw.service.ai;

import com.openai.core.http.Headers;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.RateLimitException;
import com.springclaw.service.ai.ModelAccessTestSupport.Probe;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.List;

import static com.springclaw.service.ai.ModelAccessTestSupport.probe;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 换栈护栏:{@link GuardedChatModel} 的两条规则——流在收到结束原因前断开要以错误结束;
 * SDK 的 IO 类错误要把 cause 链上第一个有文案的 cause 带进信息。用按脚本应答的假 ChatModel 驱动,不连网络。
 */
class GuardedChatModelTest {

    private static final Prompt PROMPT = new Prompt("你好");
    private static final ChatOptions OPTIONS = OpenAiChatOptions.builder().model("scripted-model").build();

    @Test
    void streamWithoutFinishReasonEndsWithTruncationError() throws InterruptedException {
        GuardedChatModel model = new GuardedChatModel(streaming(Flux.just(chunk("一"), chunk("二"))));

        Probe<ChatResponse> probe = probe(model.stream(PROMPT));

        assertThat(probe.completed()).isFalse();
        assertThat(probe.error()).isInstanceOf(ModelStreamTruncatedException.class);
    }

    @Test
    void streamWithFinishReasonCompletesNormally() throws InterruptedException {
        GuardedChatModel model = new GuardedChatModel(streaming(
                Flux.just(chunk("一"), chunk("二"), finishedChunk("三", "stop"))));

        Probe<ChatResponse> probe = probe(model.stream(PROMPT));

        assertThat(probe.completed()).isTrue();
        assertThat(probe.error()).isNull();
        assertThat(probe.items()).hasSize(3);
    }

    @Test
    void emptyStreamIsTreatedAsTruncated() throws InterruptedException {
        GuardedChatModel model = new GuardedChatModel(streaming(Flux.empty()));

        Probe<ChatResponse> probe = probe(model.stream(PROMPT));

        assertThat(probe.error()).isInstanceOf(ModelStreamTruncatedException.class);
    }

    @Test
    void callIsNotCheckedForTruncation() {
        ChatResponse response = chunk("没有结束原因的回答");
        GuardedChatModel model = new GuardedChatModel(
                new ScriptedChatModel(Flux.empty(), response, null, OPTIONS));

        assertThat(model.call(PROMPT)).isSameAs(response);
    }

    @Test
    void callIoFailureMessageCarriesRootCause() {
        OpenAIIoException failure =
                new OpenAIIoException("Request failed", new ConnectException("Failed to connect to /127.0.0.1:5"));
        GuardedChatModel model = new GuardedChatModel(new ScriptedChatModel(Flux.empty(), null, failure, OPTIONS));

        Throwable thrown = catchThrowable(() -> model.call(PROMPT));

        assertThat(thrown).isInstanceOf(ModelCallException.class);
        assertThat(thrown.getMessage())
                .contains("Request failed")
                .contains("Failed to connect")
                .contains("ConnectException");
        assertThat(thrown.getCause()).isSameAs(failure);
    }

    @Test
    void ioFailureMessageCarriesRootCause() throws InterruptedException {
        OpenAIIoException failure = new OpenAIIoException("Stream failed", new SocketTimeoutException("timeout"));
        GuardedChatModel model = new GuardedChatModel(streaming(Flux.error(failure)));

        Probe<ChatResponse> probe = probe(model.stream(PROMPT));

        assertThat(probe.error()).isInstanceOf(ModelCallException.class);
        assertThat(probe.error().getMessage()).contains("timeout").contains("SocketTimeoutException");
        assertThat(probe.error().getCause()).isSameAs(failure);
    }

    @Test
    void ioFailureMessageKeepsTimeoutOverDeeperSocketClosed() throws InterruptedException {
        // SocketTimeoutException 没有 (String, Throwable) 构造器,深层 cause 只能这样挂
        SocketTimeoutException timeout = new SocketTimeoutException("timeout");
        timeout.initCause(new SocketException("Socket closed"));
        OpenAIIoException failure = new OpenAIIoException("Stream failed", timeout);
        GuardedChatModel model = new GuardedChatModel(streaming(Flux.error(failure)));

        Probe<ChatResponse> probe = probe(model.stream(PROMPT));

        assertThat(probe.error()).isInstanceOf(ModelCallException.class);
        assertThat(probe.error().getMessage())
                .contains("SocketTimeoutException")
                .contains("timeout")
                .doesNotContain("Socket closed");
    }

    @Test
    void ioFailureMessageSkipsCauseWithoutMessage() throws InterruptedException {
        OpenAIIoException failure =
                new OpenAIIoException("Stream failed", new IOException(new ConnectException("Connection refused")));
        GuardedChatModel model = new GuardedChatModel(streaming(Flux.error(failure)));

        Probe<ChatResponse> probe = probe(model.stream(PROMPT));

        assertThat(probe.error()).isInstanceOf(ModelCallException.class);
        assertThat(probe.error().getMessage()).contains("ConnectException").contains("Connection refused");
    }

    @Test
    void ioFailureWithoutCauseIsPassedThrough() throws InterruptedException {
        OpenAIIoException failure = new OpenAIIoException("Stream failed");
        GuardedChatModel model = new GuardedChatModel(streaming(Flux.error(failure)));

        Probe<ChatResponse> probe = probe(model.stream(PROMPT));

        assertThat(probe.error()).isSameAs(failure);
    }

    @Test
    void httpErrorIsPassedThrough() throws InterruptedException {
        RateLimitException failure = RateLimitException.builder().headers(Headers.builder().build()).build();
        GuardedChatModel model = new GuardedChatModel(streaming(Flux.error(failure)));

        Probe<ChatResponse> probe = probe(model.stream(PROMPT));

        assertThat(probe.error()).isSameAs(failure);
    }

    @Test
    void optionsDelegate() {
        ScriptedChatModel delegate = streaming(Flux.empty());

        assertThat(new GuardedChatModel(delegate).getOptions()).isSameAs(delegate.getOptions());
    }

    private static ScriptedChatModel streaming(Flux<ChatResponse> chunks) {
        return new ScriptedChatModel(chunks, null, null, OPTIONS);
    }

    private static ChatResponse chunk(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static ChatResponse finishedChunk(String text, String finishReason) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text),
                ChatGenerationMetadata.builder().finishReason(finishReason).build())));
    }

    /** 按脚本应答的假模型:stream 发 {@code chunks};call 抛 {@code callFailure},没有就原样返回 {@code callResponse}。 */
    private record ScriptedChatModel(Flux<ChatResponse> chunks, ChatResponse callResponse,
                                     RuntimeException callFailure, ChatOptions options) implements ChatModel {

        @Override
        public ChatResponse call(Prompt prompt) {
            if (callFailure != null) {
                throw callFailure;
            }
            return callResponse;
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return chunks;
        }

        @Override
        public ChatOptions getOptions() {
            return options;
        }
    }
}
