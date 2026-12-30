package com.springclaw.service.ai;

import tools.jackson.databind.JsonNode;
import com.springclaw.config.ai.EmbeddingConfig;
import com.springclaw.config.ai.SpringClawAiProperties;
import com.springclaw.config.ai.SpringClawEmbeddingProperties;
import com.springclaw.service.ai.ModelAccessTestSupport.Probe;
import com.springclaw.service.ai.ModelAccessTestSupport.TwoProviders;
import com.springclaw.service.chat.impl.ChatResponsePolicyService;
import com.springclaw.service.chat.impl.ModelTransportGuardService;
import com.springclaw.testsupport.ScriptedModelServer;
import com.springclaw.testsupport.ScriptedModelServer.RecordedRequest;
import com.springclaw.testsupport.ScriptedModelServer.Reply;
import com.springclaw.testsupport.ScriptedModelServer.StreamPiece;
import com.springclaw.testsupport.UpgradeBaseline;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.embedding.EmbeddingModel;

import java.net.ServerSocket;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

import static com.springclaw.service.ai.ModelAccessTestSupport.API_KEY;
import static com.springclaw.service.ai.ModelAccessTestSupport.MODEL_A;
import static com.springclaw.service.ai.ModelAccessTestSupport.call;
import static com.springclaw.service.ai.ModelAccessTestSupport.guard;
import static com.springclaw.service.ai.ModelAccessTestSupport.probe;
import static com.springclaw.service.ai.ModelAccessTestSupport.properties;
import static com.springclaw.service.ai.ModelAccessTestSupport.servers;
import static com.springclaw.service.ai.ModelAccessTestSupport.service;
import static com.springclaw.service.ai.ModelAccessTestSupport.stream;
import static com.springclaw.service.ai.ModelAccessTestSupport.withoutMessageAggregatorLogs;
import static com.springclaw.testsupport.ScriptedModelServer.failure;
import static com.springclaw.testsupport.ScriptedModelServer.streamCut;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 换栈护栏:模型请求线格式基线。记下旧栈(Spring AI 1.1.2)发给模型的聊天请求体、嵌入请求体、
 * 各种失败场景的判定表与 BeanOutputConverter 的格式说明,升级后逐条比对。
 */
class ModelWireBaselineTest {

    /** 失败场景共用的读超时:stall 场景的第二片延迟 5 秒,要超过它才会出错。 */
    private static final int READ_TIMEOUT_SECONDS = 2;

    /** 失败文案里的端口是本次运行随机分配的(ServerSocket(0)、ScriptedModelServer 绑的 127.0.0.1:0),记成占位符,否则两次跑出的基线不同。 */
    private static final Pattern LOOPBACK_PORT = Pattern.compile("(?<=127\\.0\\.0\\.1:)\\d+");

    record ProbeRecord(String name, int count) {
    }

    /** 一个场景的判定:是否正常完成、异常类型、是否算传输故障、直接 markFailure 后供应商是否冷却、简化后的失败文案。 */
    record Decision(boolean completed, String errorType, boolean transportFailure, boolean coolsDown, String reason) {
    }

    @Test
    void chatRequestKeepsModelVisibleFields() throws Exception {
        try (TwoProviders providers = servers()) {
            AiProviderService service = service(properties(providers.a().baseUrl(), providers.b().baseUrl(), 10));

            call(service);

            RecordedRequest request = providers.a().requests().get(0);
            JsonNode body = UpgradeBaseline.newMapper().readTree(request.body());
            assertThat(body.path("model").textValue()).isEqualTo(MODEL_A);
            assertThat(body.path("temperature").decimalValue()).isEqualByComparingTo("0.2");
            assertThat(body.path("stream").booleanValue()).isFalse();
            assertThat(body.path("messages").get(0).path("role").textValue()).isEqualTo("system");
            assertThat(body.path("messages").get(0).path("content").textValue()).isEqualTo("你是助手");
            assertThat(body.path("messages").get(1).path("role").textValue()).isEqualTo("user");
            assertThat(body.path("messages").get(1).path("content").textValue()).isEqualTo("你好");
            assertThat(request.headers().get("authorization")).isEqualTo("Bearer test-upgrade-key");
        }
    }

    @Test
    void chatRequestBodyBeforeUpgrade() throws Exception {
        try (TwoProviders providers = servers()) {
            AiProviderService service = service(properties(providers.a().baseUrl(), providers.b().baseUrl(), 10));

            call(service);

            UpgradeBaseline.assertEqualsToBaseline("chat-request-body",
                    UpgradeBaseline.canonicalJson(providers.a().requests().get(0).body()));
        }
    }

    @Test
    void failureDecisionsTable() throws Exception {
        Map<String, Decision> table = new LinkedHashMap<>();
        table.put("connectRefused", connectRefusedDecision());
        // stall 场景的读超时堆栈由 Spring AI 的 MessageAggregator 在框架内部打,与被测行为无关,这一段压掉
        table.put("stall", withoutMessageAggregatorLogs(() -> streamDecision(ScriptedModelServer.stream(
                StreamPiece.content("一半"), StreamPiece.contentAfter(5000, "后半")))));
        table.put("http429WithKeyword", callDecision(failure(429,
                "{\"error\":{\"message\":\"Requests rate limit exceeded\",\"type\":\"rate_limit\"}}")));
        table.put("http429WithoutKeyword", callDecision(failure(429,
                "{\"error\":{\"code\":\"RATE_LIMITED\",\"msg\":\"slow down\"}}")));
        table.put("http503", callDecision(failure(503, "{\"error\":{\"message\":\"upstream unavailable\"}}")));
        table.put("http401", callDecision(failure(401, "{\"error\":{\"message\":\"bad key\"}}")));
        table.put("nonJson200", callDecision(failure(200, "not json at all")));
        table.put("streamCut", streamDecision(streamCut(StreamPiece.content("前半"), StreamPiece.content("后半"))));

        UpgradeBaseline.assertEqualsToBaseline("failure-decisions", UpgradeBaseline.canonicalJson(table));
    }

    @Test
    void embeddingRequestHitsEmbeddingsPath() throws Exception {
        try (TwoProviders providers = servers()) {
            SpringClawEmbeddingProperties embeddingProperties = new SpringClawEmbeddingProperties();
            embeddingProperties.setApiKey(API_KEY);
            embeddingProperties.setBaseUrl(providers.a().baseUrl() + "/v1");
            OpenAiClients.Clients clients = new EmbeddingConfig().openClawEmbeddingClients(
                    embeddingProperties, new SpringClawAiProperties(), ObservationRegistry.NOOP, "/embeddings");
            EmbeddingModel embeddingModel = new EmbeddingConfig().openClawEmbeddingModel(
                    clients, embeddingProperties, ObservationRegistry.NOOP);

            assertThat(embeddingModel.embed("你好")).isNotEmpty();

            RecordedRequest request = providers.a().requests().get(0);
            assertThat(request.path()).isEqualTo("/v1/embeddings");
            assertThat(UpgradeBaseline.newMapper().readTree(request.body()).path("model").textValue())
                    .isEqualTo("text-embedding-v4");
            UpgradeBaseline.assertEqualsToBaseline("embedding-request-body",
                    UpgradeBaseline.canonicalJson(request.body()));
        }
    }

    @Test
    void beanOutputConverterFormat() {
        BeanOutputConverter<ProbeRecord> converter = new BeanOutputConverter<>(ProbeRecord.class);

        UpgradeBaseline.assertEqualsToBaseline("bean-output-converter-format", converter.getFormat());

        assertThat(converter.convert("{\"name\":\"a\",\"count\":1}")).isEqualTo(new ProbeRecord("a", 1));
    }

    private static Decision callDecision(Reply reply) throws Exception {
        try (TwoProviders providers = servers()) {
            providers.a().reset(reply);
            return decide(failingService(providers), false);
        }
    }

    private static Decision streamDecision(Reply reply) throws Exception {
        try (TwoProviders providers = servers()) {
            providers.a().reset(reply);
            return decide(failingService(providers), true);
        }
    }

    /** 只有 primary 被调用;qwen 的地址只是让配置合法,随便给一个不会被访问的。 */
    private static Decision connectRefusedDecision() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        return decide(service(properties("http://127.0.0.1:" + closedPort, "http://127.0.0.1:1",
                READ_TIMEOUT_SECONDS)), false);
    }

    private static AiProviderService failingService(TwoProviders providers) {
        return service(properties(providers.a().baseUrl(), providers.b().baseUrl(), READ_TIMEOUT_SECONDS));
    }

    private static Decision decide(AiProviderService service, boolean streaming) throws InterruptedException {
        ModelTransportGuardService guard = guard();
        Throwable error;
        boolean completed;
        if (streaming) {
            Probe<String> probe = probe(stream(service));
            error = probe.error();
            completed = probe.completed();
        } else {
            error = catchThrowable(() -> call(service));
            completed = error == null;
        }
        if (error != null) {
            guard.markFailure("primary", error);
        }
        return new Decision(
                completed,
                error == null ? null : error.getClass().getSimpleName(),
                error != null && guard.isTransportFailure(error),
                guard.isProviderCoolingDown("primary"),
                // 先换端口再简化:simplifyFailureReason 按子串判 "502"/"503"/"504"/"429",
                // 随机端口号里碰巧带这些数字时会被误判成上游错误,记进基线就坏了
                error == null ? null : new ChatResponsePolicyService("").simplifyFailureReason(
                        withPortPlaceholder(error.getMessage())));
    }

    private static String withPortPlaceholder(String reason) {
        return reason == null ? null : LOOPBACK_PORT.matcher(reason).replaceAll("<port>");
    }
}
