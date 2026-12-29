package com.springclaw.service.ai;

import com.springclaw.service.ai.ModelAccessTestSupport.EchoTool;
import com.springclaw.service.ai.ModelAccessTestSupport.Probe;
import com.springclaw.service.ai.ModelAccessTestSupport.TwoProviders;
import com.springclaw.service.chat.impl.ModelCallExecutor;
import com.springclaw.service.chat.impl.ModelTransportGuardService;
import com.springclaw.service.chat.impl.SemanticMemoryAdvisor;
import com.springclaw.service.memory.MemoryService;
import com.springclaw.service.usage.TokenCacheUsageExtractor;
import com.springclaw.testsupport.ScriptedModelServer;
import com.springclaw.testsupport.ScriptedModelServer.StreamPiece;
import com.springclaw.testsupport.ScriptedModelServer.Usage;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.document.Document;

import java.net.ServerSocket;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.springclaw.service.ai.ModelAccessTestSupport.MODEL_A;
import static com.springclaw.service.ai.ModelAccessTestSupport.call;
import static com.springclaw.service.ai.ModelAccessTestSupport.executor;
import static com.springclaw.service.ai.ModelAccessTestSupport.guard;
import static com.springclaw.service.ai.ModelAccessTestSupport.probe;
import static com.springclaw.service.ai.ModelAccessTestSupport.properties;
import static com.springclaw.service.ai.ModelAccessTestSupport.servers;
import static com.springclaw.service.ai.ModelAccessTestSupport.service;
import static com.springclaw.service.ai.ModelAccessTestSupport.stream;
import static com.springclaw.service.ai.ModelAccessTestSupport.withAdvisor;
import static com.springclaw.service.ai.ModelAccessTestSupport.withoutMessageAggregatorLogs;
import static com.springclaw.testsupport.ScriptedModelServer.answer;
import static com.springclaw.testsupport.ScriptedModelServer.answerWithUsage;
import static com.springclaw.testsupport.ScriptedModelServer.failure;
import static com.springclaw.testsupport.ScriptedModelServer.streamCut;
import static com.springclaw.testsupport.ScriptedModelServer.toolCall;
import static com.springclaw.testsupport.ScriptedModelServer.toolCallWithReasoning;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 换栈护栏:模型接入层(供应商地址拼接、超时、故障切换、工具调用、语义召回、token 缓存统计)的现状行为。
 * 全部经进程内假模型驱动真实的 AiProviderService → ChatClient 链路,不碰任何真实模型服务。
 */
class ModelAccessGuardTest {

    /** 让执行器真实打一次模型:不带 system,只要一句 user 的话。 */
    private static final ModelCallExecutor.ModelOperation<String> ASK =
            client -> client.chatClient().prompt().user("你好").call().content();

    private static final String DEFAULT_ANSWER = "默认回答";

    @Test
    void baseUrlWithoutVersionSegmentGetsExactlyOneV1() throws Exception {
        try (TwoProviders providers = servers()) {
            AiProviderService service = service(properties(providers.a().baseUrl(), providers.b().baseUrl(), 10));

            call(service);

            assertThat(providers.a().requests().get(0).path()).isEqualTo("/v1/chat/completions");
        }
    }

    @Test
    void baseUrlWithVersionSegmentOrTrailingSlashIsNotDuplicated() throws Exception {
        try (TwoProviders providers = servers()) {
            ScriptedModelServer a = providers.a();
            Map<String, String> expectedPaths = new LinkedHashMap<>();
            expectedPaths.put(a.baseUrl() + "/v1", "/v1/chat/completions");
            expectedPaths.put(a.baseUrl() + "/v1/", "/v1/chat/completions");
            expectedPaths.put(a.baseUrl() + "/api/coding/v3", "/api/coding/v3/chat/completions");

            for (Map.Entry<String, String> testCase : expectedPaths.entrySet()) {
                call(service(properties(testCase.getKey(), providers.b().baseUrl(), 10)));

                assertThat(a.requests().get(a.requestCount() - 1).path())
                        .as("base url %s", testCase.getKey())
                        .isEqualTo(testCase.getValue());
            }
        }
    }

    @Test
    void longStreamIsNotCutByWholeRequestTimeout() throws Exception {
        try (TwoProviders providers = servers()) {
            // 五片各等 600 毫秒,整条约 3 秒,明显长于 2 秒的超时;每片之间的空闲都远小于超时
            providers.a().reset(ScriptedModelServer.stream(
                    StreamPiece.contentAfter(600, "一"),
                    StreamPiece.contentAfter(600, "二"),
                    StreamPiece.contentAfter(600, "三"),
                    StreamPiece.contentAfter(600, "四"),
                    StreamPiece.contentAfter(600, "五")));
            AiProviderService service = service(properties(providers.a().baseUrl(), providers.b().baseUrl(), 2));

            Probe<String> probe = probe(stream(service));

            assertThat(probe.completed()).isTrue();
            assertThat(probe.error()).isNull();
            assertThat(String.join("", probe.items())).isEqualTo("一二三四五");
        }
    }

    @Test
    void stallLongerThanReadTimeoutEndsWithError() throws Exception {
        try (TwoProviders providers = servers()) {
            providers.a().reset(ScriptedModelServer.stream(
                    StreamPiece.content("先到的一半"),
                    StreamPiece.contentAfter(5000, "迟到的后半")));
            AiProviderService service = service(properties(providers.a().baseUrl(), providers.b().baseUrl(), 2));

            long startedAt = System.currentTimeMillis();
            // 读超时的堆栈由 Spring AI 的 MessageAggregator 在框架内部打,与被测行为无关,这一段压掉
            Probe<String> probe = withoutMessageAggregatorLogs(() -> probe(stream(service)));
            long elapsedMillis = System.currentTimeMillis() - startedAt;

            assertThat(probe.completed()).isFalse();
            assertThat(probe.error()).isNotNull();
            assertThat(elapsedMillis).isLessThan(4500);
        }
    }

    @Test
    void connectionRefusedIsTransportFailure() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        ModelTransportGuardService guard = guard();
        // 只有 primary 被调用;qwen 的地址只是让配置合法,随便给一个不会被访问的
        AiProviderService service = service(properties("http://127.0.0.1:" + closedPort, "http://127.0.0.1:1", 2));

        Throwable thrown = catchThrowable(() -> call(service));

        assertThat(thrown).isNotNull();
        assertThat(guard.isTransportFailure(thrown)).isTrue();
    }

    @Test
    void providerErrorSwitchesToNextProvider() throws Exception {
        try (TwoProviders providers = servers()) {
            providers.a().reset(failure(429,
                    "{\"error\":{\"message\":\"Requests rate limit exceeded\",\"type\":\"rate_limit\"}}"));
            AiProviderService service = service(properties(providers.a().baseUrl(), providers.b().baseUrl(), 10));
            AiProviderService.ActiveChatClient active = service.activeClient();

            ModelCallExecutor.ModelCallResult<String> result = executor(service, guard()).execute(active, "test", true, ASK);

            assertThat(result.value()).isEqualTo(DEFAULT_ANSWER);
            assertThat(result.client().providerId()).isEqualTo("qwen");
            assertThat(providers.a().requestCount()).isEqualTo(1);
        }
    }

    @Test
    void gatewayErrorSwitchesToNextProvider() throws Exception {
        try (TwoProviders providers = servers()) {
            providers.a().reset(failure(503, "{\"error\":{\"message\":\"upstream unavailable\"}}"));
            AiProviderService service = service(properties(providers.a().baseUrl(), providers.b().baseUrl(), 10));
            AiProviderService.ActiveChatClient active = service.activeClient();

            ModelCallExecutor.ModelCallResult<String> result = executor(service, guard()).execute(active, "test", true, ASK);

            assertThat(result.value()).isEqualTo(DEFAULT_ANSWER);
            assertThat(result.client().providerId()).isEqualTo("qwen");
            assertThat(providers.a().requestCount()).isEqualTo(1);
        }
    }

    @Test
    void unauthorizedErrorDoesNotSwitchAndDoesNotCool() throws Exception {
        try (TwoProviders providers = servers()) {
            providers.a().reset(failure(401, "{\"error\":{\"message\":\"bad key\"}}"));
            ModelTransportGuardService guard = guard();
            AiProviderService service = service(properties(providers.a().baseUrl(), providers.b().baseUrl(), 10));
            AiProviderService.ActiveChatClient active = service.activeClient();

            Throwable thrown = catchThrowable(() -> executor(service, guard).execute(active, "test", true, ASK));

            assertThat(thrown).isNotNull();
            assertThat(providers.a().requestCount()).isEqualTo(1);
            assertThat(providers.b().requestCount()).isEqualTo(0);
            assertThat(guard.isModelCoolingDown("primary", MODEL_A)).isFalse();
            assertThat(guard.isProviderCoolingDown("primary")).isFalse();
        }
    }

    @Test
    void nonJsonSuccessResponseMustSwitch() throws Exception {
        try (TwoProviders providers = servers()) {
            providers.a().reset(failure(200, "not json at all"));
            ModelTransportGuardService guard = guard();
            AiProviderService service = service(properties(providers.a().baseUrl(), providers.b().baseUrl(), 10));
            AiProviderService.ActiveChatClient active = service.activeClient();

            ModelCallExecutor.ModelCallResult<String> result = executor(service, guard).execute(active, "test", true, ASK);

            assertThat(result.value()).isEqualTo(DEFAULT_ANSWER);
            assertThat(result.client().providerId()).isEqualTo("qwen");
            assertThat(providers.a().requestCount()).isEqualTo(1);
            // 旧栈现状:切换成功后执行器直接返回,不再调 markProviderFailure,所以只冷却失败的模型、不冷却整个供应商
            assertThat(guard.isModelCoolingDown("primary", MODEL_A)).isTrue();
            assertThat(guard.isProviderCoolingDown("primary")).isFalse();
        }
    }

    @Test
    void reasoningContentIsNotSentBack() throws Exception {
        try (TwoProviders providers = servers()) {
            providers.a().reset(
                    toolCallWithReasoning("call-1", "echo", "{\"text\":\"hi\"}", "思考内容不得回传"),
                    answer("hi"));
            AiProviderService service = service(properties(providers.a().baseUrl(), providers.b().baseUrl(), 10));
            AiProviderService.ActiveChatClient active = service.activeClient();

            String result = active.chatClient().prompt().user("你好").tools(new EchoTool()).call().content();

            assertThat(result).isEqualTo("hi");
            assertThat(providers.a().requests().get(1).body())
                    .doesNotContain("reasoning_content")
                    .doesNotContain("思考内容不得回传");
        }
    }

    @Test
    void semanticRecallRunsOncePerRequestEvenWithToolCalls() throws Exception {
        try (TwoProviders providers = servers()) {
            providers.a().reset(toolCall("call-1", "echo", "{\"text\":\"hi\"}"), answer("hi"));
            AiProviderService service = service(properties(providers.a().baseUrl(), providers.b().baseUrl(), 10));
            MemoryService memoryService = mock(MemoryService.class);
            when(memoryService.recallBySession(eq("s-1"), anyString(), anyInt()))
                    .thenReturn(List.of(new Document("记住的内容")));
            ChatClient chatClient = withAdvisor(service.activeClient().chatClient(),
                    new SemanticMemoryAdvisor(memoryService, 8, 400));

            // 会话 ID 走 advisor 参数,与生产代码 ConversationAdvisorSupport.apply 同一接法;
            // .toolContext(...) 只进工具回调的 ToolContext,advisor 的 request.context() 看不到
            String result = chatClient.prompt().user("你好")
                    .advisors(spec -> spec.params(Map.of(
                            "chat_memory_conversation_id", "s-1",
                            "springclaw.user_id", "u-1")))
                    .tools(new EchoTool())
                    .call().content();

            assertThat(result).isEqualTo("hi");
            verify(memoryService, times(1)).recallBySession(eq("s-1"), anyString(), anyInt());
        }
    }

    @Disabled("旧栈现状:TokenCacheUsageExtractor 只认 get/is 风格的访问器,读不到 OpenAiApi.Usage 这类 record 里的"
            + " prompt_tokens_details.cached_tokens,hitTokens 为 null(rawUsageJson 里其实有 cached_tokens:5);"
            + "设计文档附录 A「现状实测」未登记这条;升级后在 Task 10/11 启用")
    @Test
    void cachedPromptTokensAreReported() throws Exception {
        try (TwoProviders providers = servers()) {
            providers.a().reset(answerWithUsage("ok", new Usage(11, 7, 5)));
            AiProviderService service = service(properties(providers.a().baseUrl(), providers.b().baseUrl(), 10));

            ChatResponse response = service.activeClient().chatClient().prompt().user("你好").call().chatResponse();

            assertThat(TokenCacheUsageExtractor
                    .extract(response.getMetadata().getUsage().getPromptTokens(), response.getMetadata().getUsage())
                    .hitTokens()).isEqualTo(5);
        }
    }

    @Disabled("旧栈现状:见设计文档附录 A「现状实测」;升级后在 Task 10/11 启用。"
            + "现状:半截流被当成正常结束,completed=true、error=null")
    @Test
    void streamCutMidStreamMustFail() throws Exception {
        try (TwoProviders providers = servers()) {
            providers.a().reset(streamCut(StreamPiece.content("前半"), StreamPiece.content("后半")));
            ModelTransportGuardService guard = guard();
            AiProviderService service = service(properties(providers.a().baseUrl(), providers.b().baseUrl(), 10));

            Probe<String> probe = probe(stream(service));

            assertThat(probe.completed()).isFalse();
            assertThat(probe.error()).isNotNull();
            assertThat(guard.isTransportFailure(probe.error())).isTrue();
            assertThat(probe.error().getMessage()).contains("premature end of stream");
        }
    }

    @Disabled("旧栈现状:见设计文档附录 A「现状实测」;升级后在 Task 10/11 启用。"
            + "现状:429 只认响应体里的 rate limit / too many requests 关键词,没有关键词就不算传输故障,原样抛出 NonTransientAiException")
    @Test
    void rateLimitWithoutKeywordsMustSwitch() throws Exception {
        try (TwoProviders providers = servers()) {
            providers.a().reset(failure(429, "{\"error\":{\"code\":\"RATE_LIMITED\",\"msg\":\"slow down\"}}"));
            AiProviderService service = service(properties(providers.a().baseUrl(), providers.b().baseUrl(), 10));
            AiProviderService.ActiveChatClient active = service.activeClient();

            ModelCallExecutor.ModelCallResult<String> result = executor(service, guard()).execute(active, "test", true, ASK);

            assertThat(result.value()).isEqualTo(DEFAULT_ANSWER);
            assertThat(result.client().providerId()).isEqualTo("qwen");
            assertThat(providers.a().requestCount()).isEqualTo(1);
        }
    }
}
