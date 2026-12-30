package com.springclaw.service.chat.impl;

import com.openai.core.http.Headers;
import com.openai.errors.InternalServerException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIInvalidDataException;
import com.openai.errors.RateLimitException;
import com.openai.errors.UnauthorizedException;
import com.openai.errors.UnexpectedStatusCodeException;
import com.springclaw.service.ai.AiProviderService;
import com.springclaw.service.ai.ModelCallException;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.net.SocketException;
import java.net.SocketTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ModelTransportGuardServiceTest {

    @Test
    void shouldCreateModelTransportGuardBeanWhenSpringResolvesConstructors() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ChatResponsePolicyService.class, () -> new ChatResponsePolicyService(""));
            context.register(ModelTransportGuardService.class);

            context.refresh();

            assertThat(context.getBean(ModelTransportGuardService.class)).isNotNull();
        }
    }

    @Test
    void shouldNotDisableWholeProviderForSingleReadTimeout() {
        ModelTransportGuardService guardService = new ModelTransportGuardService(new ChatResponsePolicyService(""), 30);

        guardService.markProviderFailure("deepseek", new SocketTimeoutException("Read timed out"));

        assertThat(guardService.isModelCallEnabled(activeClient())).isTrue();
    }

    @Test
    void shouldTreatPrematureEofAsTransportFailureWithoutProviderCooldown() {
        ModelTransportGuardService guardService = new ModelTransportGuardService(new ChatResponsePolicyService(""), 30);
        RuntimeException failure = new RuntimeException("Premature EOF");

        assertThat(guardService.isTransportFailure(failure)).isTrue();

        guardService.markProviderFailure("deepseek", failure);

        assertThat(guardService.isModelCallEnabled(activeClient())).isTrue();
    }

    @Test
    void shouldCooldownProviderAfterRepeatedTimeouts() {
        ModelTransportGuardService guardService = new ModelTransportGuardService(new ChatResponsePolicyService(""), 30);

        guardService.markProviderFailure("deepseek", new SocketTimeoutException("Read timed out"));
        assertThat(guardService.isModelCallEnabled(activeClient())).isTrue();

        guardService.markProviderFailure("deepseek", new SocketTimeoutException("Read timed out"));
        assertThat(guardService.isModelCallEnabled(activeClient())).isFalse();
    }

    @Test
    void shouldReportRecentPrematureEofInsteadOfConfigurationIssue() {
        ModelTransportGuardService guardService = new ModelTransportGuardService(new ChatResponsePolicyService(""), 30);

        guardService.markProviderFailure("deepseek", new RuntimeException("Premature EOF"));

        assertThat(guardService.disabledModelReason(activeClient()))
                .contains("上游模型服务连接中断")
                .doesNotContain("未配置可用模型提供方");
    }

    @Test
    void ioExceptionIsTransportFailure() {
        ModelTransportGuardService guardService = new ModelTransportGuardService(new ChatResponsePolicyService(""), 30);

        assertThat(guardService.isTransportFailure(
                new OpenAIIoException("Stream failed", new SocketTimeoutException("timeout")))).isTrue();
    }

    @Test
    void invalidDataExceptionIsTransportFailure() {
        ModelTransportGuardService guardService = new ModelTransportGuardService(new ChatResponsePolicyService(""), 30);

        assertThat(guardService.isTransportFailure(new OpenAIInvalidDataException("Error reading response"))).isTrue();
    }

    @Test
    void rateLimitWithoutKeywordsIsTransportFailure() {
        ModelTransportGuardService guardService = new ModelTransportGuardService(new ChatResponsePolicyService(""), 30);
        RateLimitException failure = RateLimitException.builder().headers(Headers.builder().build()).build();

        assertThat(failure.getMessage()).doesNotContain("rate limit").doesNotContain("too many requests");
        assertThat(guardService.isTransportFailure(failure)).isTrue();
    }

    @Test
    void serverErrorIsTransportFailure() {
        ModelTransportGuardService guardService = new ModelTransportGuardService(new ChatResponsePolicyService(""), 30);

        assertThat(guardService.isTransportFailure(
                InternalServerException.builder().statusCode(500).headers(Headers.builder().build()).build())).isTrue();
    }

    @Test
    void clientErrorIsNotTransportFailure() {
        ModelTransportGuardService guardService = new ModelTransportGuardService(new ChatResponsePolicyService(""), 30);

        assertThat(guardService.isTransportFailure(
                UnauthorizedException.builder().headers(Headers.builder().build()).build())).isFalse();
        assertThat(guardService.isTransportFailure(
                UnexpectedStatusCodeException.builder().statusCode(404).headers(Headers.builder().build()).build())).isFalse();
    }

    @Test
    void plainRuntimeErrorIsNotTransportFailure() {
        ModelTransportGuardService guardService = new ModelTransportGuardService(new ChatResponsePolicyService(""), 30);

        assertThat(guardService.isTransportFailure(new IllegalStateException("x"))).isFalse();
    }

    @Test
    void modelCallFailureReasonUsesWrappedMessage() {
        ModelTransportGuardService guardService = new ModelTransportGuardService(new ChatResponsePolicyService(""), 30);
        SocketTimeoutException timeout = new SocketTimeoutException("timeout");
        timeout.initCause(new SocketException("Socket closed"));
        ModelCallException failure = new ModelCallException("Stream failed (SocketTimeoutException: timeout)",
                new OpenAIIoException("Stream failed", timeout));

        guardService.markProviderFailure("deepseek", failure);
        guardService.markProviderFailure("deepseek", failure);

        assertThat(guardService.isModelCallEnabled(activeClient())).isFalse();
        assertThat(guardService.disabledModelReason(activeClient()))
                .contains("上游模型响应超时")
                .doesNotContain("Socket closed");
    }

    private AiProviderService.ActiveChatClient activeClient() {
        return new AiProviderService.ActiveChatClient(
                "deepseek",
                "deepseek-v4-pro",
                "https://api.deepseek.com",
                mock(ChatClient.class),
                true,
                ""
        );
    }
}
