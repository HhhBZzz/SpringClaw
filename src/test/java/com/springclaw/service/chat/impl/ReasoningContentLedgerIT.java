package com.springclaw.service.chat.impl;

import com.springclaw.runtime.contract.SessionAccessClaim;
import com.springclaw.runtime.memory.contract.MemoryScope;
import com.springclaw.service.agent.AgentDecision;
import com.springclaw.service.agent.AgentDecisionRequest;
import com.springclaw.service.agent.AgentDecisionService;
import com.springclaw.service.agent.AgentRunTraceEvent;
import com.springclaw.service.agent.AgentRunTraceService;
import com.springclaw.service.agent.EngineSelector;
import com.springclaw.service.auth.AuthService;
import com.springclaw.service.chat.async.AsyncChatResultStore;
import com.springclaw.service.chat.async.ChatMessageProducer;
import com.springclaw.scheduled.ToolProposalCleanupTask;
import com.springclaw.tool.runtime.ToolOrchestrator;
import com.springclaw.testsupport.ScriptedModelServer;
import com.springclaw.testsupport.UpgradeBaseline;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.springclaw.testsupport.ScriptedModelServer.answer;
import static com.springclaw.testsupport.ScriptedModelServer.toolCallWithReasoning;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 换栈护栏(验收标准第 11 条):假模型带着思考内容调用工具之后,思考内容不出现在给用户的输出里、
 * 不回传给模型、不进账本。经真实 HTTP 端口打完整应用,引擎固定为真实的 {@link ModelLedStreamEngine},
 * 只把路由决策、工具选择与异步/定时这些与被测行为无关的协作者换成 mock。
 */
@SpringBootTest(properties = {
        "spring.ai.model.chat=none",
        "spring.ai.model.embedding=none",
        "springclaw.context.snapshot.factory-enabled=true",
        "springclaw.memory.frame.enabled=true",
        "springclaw.memory.core.enabled=true",
        "springclaw.memory.core.short-term-shadow-enabled=true",
        "springclaw.redisson.enabled=true",
        "springclaw.memory.vector-enabled=false",
        "springclaw.memory.semantic-extraction.enabled=false",
        // MemoryWriteRecallIT 那组属性下 springclaw.persistence.db-enabled 取默认 false,MessageEventServiceImpl 只写本地缓存、
        // 不写 message_event,「不进账本」的断言会空过(自检时把标记拼进回答,计数仍是 0)。这里显式打开落库;
        // RuntimeStoreConsistencyGuard 要求 db-enabled=true 时 run 事件也必须落 MySQL,所以一起设
        "springclaw.persistence.db-enabled=true",
        "springclaw.runtime.lifecycle.store=mysql",
        "spring.datasource.url=jdbc:mysql://${MYSQL_HOST:127.0.0.1}:${MYSQL_PORT:3306}/${MYSQL_DB:openclaw}?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true"
}, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReasoningContentLedgerIT {

    /** 不能是 "test-key":AiProviderRuntimeFactory 把它当作「没配密钥」。 */
    private static final String API_KEY = "test-upgrade-key";

    private static final String MARKER = "REASONING-MARKER-不得出现在任何地方";

    private static final String ANSWER = "最终答案";

    private static final String TOKEN = "reasoning-ledger-token";

    private static final String USER_ID = "reasoning-ledger-user";

    private static final String SESSION_KEY = "s-1";

    private static final String CHANNEL = "api";

    private static final ObjectMapper JSON = UpgradeBaseline.newMapper();

    private static final ScriptedModelServer MODEL = startModel();

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** 假模型在整个类里只有一个,reset(...) 不清已记录的请求;每条用例记下起点,只看自己这一轮新增的请求。 */
    private int requestsBefore;

    @DynamicPropertySource
    static void stubModelEndpoints(DynamicPropertyRegistry registry) {
        for (String provider : List.of("primary", "qwen", "coding-plan", "deepseek", "volcengine-coding-plan")) {
            registry.add("springclaw.ai.providers." + provider + ".base-url", MODEL::baseUrl);
            registry.add("springclaw.ai.providers." + provider + ".api-key", () -> API_KEY);
        }
    }

    static ScriptedModelServer startModel() {
        try {
            return ScriptedModelServer.start();
        } catch (IOException ex) {
            throw new IllegalStateException("cannot start scripted model", ex);
        }
    }

    @AfterAll
    static void stopModel() {
        MODEL.close();
    }

    @Value("${local.server.port}")
    private int port;

    @MockitoBean
    private AuthService authService;

    @MockitoBean
    private AgentDecisionService agentDecisionService;

    @MockitoBean
    private ChatMessageProducer chatMessageProducer;

    @MockitoBean
    private AsyncChatResultStore asyncChatResultStore;

    @MockitoBean
    private AgentRunTraceService agentRunTraceService;

    @MockitoBean
    private ToolProposalCleanupTask toolProposalCleanupTask;

    @MockitoBean
    private EngineSelector engineSelector;

    @MockitoBean
    private ToolOrchestrator toolOrchestrator;

    @Autowired
    private ModelLedStreamEngine modelLedStreamEngine;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RedissonClient redissonClient;

    @BeforeEach
    void setUp() {
        clean();
        MODEL.reset(toolCallWithReasoning("call-1", "echo", "{\"text\":\"hi\"}", MARKER), answer(ANSWER));
        requestsBefore = MODEL.requestCount();
        stubUser(TOKEN, USER_ID);

        when(agentDecisionService.decide(any(AgentDecisionRequest.class)))
                .thenReturn(new AgentDecision(
                        "general",
                        "basic_model",
                        List.of("web"),
                        "read",
                        false,
                        "reasoning ledger"
                ));
        // 决策是 general 时 ModelLedStreamEngine.supports 不要它,真的 EngineSelector 选不到这个引擎;
        // ChatServiceImpl 只对选中的引擎调 stream()/execute(),不调 supports,所以让选择器直接返回真实的引擎 bean
        when(engineSelector.select(any(ChatContext.class), any())).thenReturn(modelLedStreamEngine);
        // 挂哪些工具由 ToolOrchestrator 按库里的技能策略决定,固定成一个测试工具
        when(toolOrchestrator.selectAgentTools(anyString(), anyString(), any(AgentDecision.class)))
                .thenReturn(new Object[]{new EchoTool()});
        // SseEventBridge.sendTrace 把 record(...) 的返回值渲染成 trace 事件,mock 默认返回 null 会 NPE
        when(agentRunTraceService.record(any(), any(), any(), any(), any(), any(), any(), any(), anyLong(), any()))
                .thenAnswer(invocation -> new AgentRunTraceEvent(
                        invocation.getArgument(3),
                        invocation.getArgument(4),
                        invocation.getArgument(5),
                        invocation.getArgument(6),
                        invocation.getArgument(7),
                        invocation.getArgument(8),
                        System.currentTimeMillis()
                ));
    }

    @Test
    void streamReplyKeepsReasoningOutOfLaterRequestsAndLedger() throws Exception {
        String sse = postStream("/api/chat/stream", "hi");

        assertThat(sse).contains(ANSWER).doesNotContain(MARKER);
        // 工具那一轮之后确实又请求了一次
        assertThat(MODEL.requestCount() - requestsBefore).isEqualTo(2);
        assertNoReasoningInRequests();
        assertThat(messages(MODEL.requests().get(requestsBefore + 1).body()))
                .anyMatch(message -> "tool".equals(message.path("role").asString("")));
        assertLedgerHasAnswerButNoMarker();

        // 同一会话再问一次:上一轮回答确实回放了,「不含标记」因此不是空话
        JsonNode second = postJson("/api/chat/send", "第二问");

        assertThat(second.path("code").asInt(-1)).isZero();
        assertThat(MODEL.requestCount() - requestsBefore).isEqualTo(3);
        List<JsonNode> third = messages(MODEL.requests().get(requestsBefore + 2).body());
        assertThat(third).anyMatch(message -> "assistant".equals(message.path("role").asString(""))
                && message.path("content").asString("").contains(ANSWER));
        assertThat(MODEL.requests().get(requestsBefore + 2).body()).doesNotContain(MARKER);
    }

    @Test
    void syncReplyKeepsReasoningOutOfLaterRequestsAndLedger() throws Exception {
        JsonNode response = postJson("/api/chat/send", "hi");

        assertThat(response.path("code").asInt(-1)).isZero();
        assertThat(response.path("data").path("answer").asString("")).isEqualTo(ANSWER);
        assertThat(MODEL.requestCount() - requestsBefore).isEqualTo(2);
        assertNoReasoningInRequests();
        assertThat(messages(MODEL.requests().get(requestsBefore + 1).body()))
                .anyMatch(message -> "tool".equals(message.path("role").asString("")));
        assertLedgerHasAnswerButNoMarker();
    }

    /** 账本里确实有这一轮的回答(所以「不含标记」不是在一张空表上空过),但不含思考内容的标记。 */
    private void assertLedgerHasAnswerButNoMarker() {
        assertThat(messageEventCount(ANSWER)).isPositive();
        assertThat(messageEventCount(MARKER)).isZero();
    }

    /** 本轮发出的每个请求体都不含标记,也不含回传思考内容的字段。 */
    private void assertNoReasoningInRequests() {
        assertThat(MODEL.requests().subList(requestsBefore, MODEL.requestCount()))
                .allSatisfy(request -> assertThat(request.body())
                        .doesNotContain(MARKER)
                        .doesNotContain("reasoning_content"));
    }

    private static List<JsonNode> messages(String requestBody) {
        JsonNode messages = JSON.readTree(requestBody).path("messages");
        assertThat(messages.isArray()).isTrue();
        List<JsonNode> result = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            result.add(messages.path(i));
        }
        return result;
    }

    private String postStream(String path, String message) throws Exception {
        HttpResponse<Stream<String>> response = HTTP.send(request(path, message), HttpResponse.BodyHandlers.ofLines());

        assertThat(response.statusCode()).isEqualTo(200);
        try (Stream<String> lines = response.body()) {
            return lines.collect(Collectors.joining("\n"));
        }
    }

    private JsonNode postJson(String path, String message) throws Exception {
        HttpResponse<String> response = HTTP.send(request(path, message), HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private HttpRequest request(String path, String message) throws Exception {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + TOKEN)
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(60))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of(
                        "sessionKey", SESSION_KEY,
                        "message", message,
                        "channel", CHANNEL,
                        "responseMode", "agent"
                ))))
                .build();
    }

    private void stubUser(String token, String userId) {
        when(authService.authenticateToken(token))
                .thenReturn(new AuthService.UserIdentity(
                        userId,
                        "USER",
                        System.currentTimeMillis() + 60_000
                ));
        when(authService.resolveRoleByUserId(userId)).thenReturn("USER");
    }

    private long messageEventCount(String marker) {
        String pattern = "%" + marker + "%";
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM message_event WHERE user_id = ? AND (content LIKE ? OR raw_payload LIKE ?)",
                Long.class,
                USER_ID,
                pattern,
                pattern
        );
    }

    private void clean() {
        jdbcTemplate.update("""
                DELETE FROM memory_index_outbox WHERE logical_memory_id IN
                (SELECT logical_memory_id FROM memory_record WHERE scope_id = ?)
                """, USER_ID);
        jdbcTemplate.update("DELETE FROM memory_record WHERE scope_id = ?", USER_ID);
        jdbcTemplate.update("DELETE FROM message_event WHERE user_id = ?", USER_ID);
        jdbcTemplate.update("DELETE FROM agent_session WHERE user_id = ?", USER_ID);
        // db-enabled=true 时每轮回答的用量也会落库
        jdbcTemplate.update("DELETE FROM llm_usage_record WHERE user_id = ?", USER_ID);
        // 两条用例共用一个会话键,上一条的对话会经 canonical 事件回放进下一条的请求;要断言「上一轮回答回放了」就得先清掉
        jdbcTemplate.update("""
                DELETE e FROM runtime_run_event e JOIN runtime_run_state s ON s.run_id = e.run_id
                WHERE s.session_key = ? AND s.user_id = ?
                """, SESSION_KEY, USER_ID);
        jdbcTemplate.update("DELETE FROM runtime_run_state WHERE session_key = ? AND user_id = ?", SESSION_KEY, USER_ID);
        MemoryScope scope = MemoryScope.from(SessionAccessClaim.personal(
                SessionAccessClaim.AcceptanceOrigin.AUTHENTICATED_API,
                CHANNEL,
                SESSION_KEY,
                USER_ID
        ));
        redissonClient.getKeys().delete(
                "springclaw:memory:short-term:v2:" + scope.scopeType().name() + ":" + scope.scopeId() + ":order",
                "springclaw:memory:short-term:v2:" + scope.scopeType().name() + ":" + scope.scopeId() + ":entry",
                "springclaw:guard:rate:" + SESSION_KEY,
                "springclaw:guard:lock:" + SESSION_KEY
        );
    }

    static class EchoTool {

        @Tool(description = "回显文本")
        public String echo(String text) {
            return text;
        }
    }
}
