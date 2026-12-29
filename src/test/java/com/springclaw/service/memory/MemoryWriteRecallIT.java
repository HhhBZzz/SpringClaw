package com.springclaw.service.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.springclaw.runtime.contract.SessionAccessClaim;
import com.springclaw.runtime.memory.contract.MemoryScope;
import com.springclaw.service.agent.AgentDecision;
import com.springclaw.service.agent.AgentDecisionRequest;
import com.springclaw.service.agent.AgentDecisionService;
import com.springclaw.service.agent.AgentEngine;
import com.springclaw.service.agent.AgentRunTraceService;
import com.springclaw.service.agent.EngineSelector;
import com.springclaw.service.auth.AuthService;
import com.springclaw.service.chat.async.AsyncChatResultStore;
import com.springclaw.service.chat.async.ChatMessageProducer;
import com.springclaw.service.chat.impl.ChatContext;
import com.springclaw.service.chat.impl.ChatExecutionResult;
import com.springclaw.scheduled.ToolProposalCleanupTask;
import com.springclaw.testsupport.StubModelServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.task.TaskExecutor;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.ai.model.chat=none",
        "spring.ai.model.embedding=none",
        "springclaw.context.snapshot.factory-enabled=true",
        "springclaw.memory.frame.enabled=true",
        "springclaw.memory.core.enabled=true",
        "springclaw.memory.core.short-term-shadow-enabled=true",
        "springclaw.redisson.enabled=true",
        "springclaw.memory.vector-enabled=false",
        "springclaw.memory.semantic-extraction.enabled=true",
        "spring.datasource.url=jdbc:mysql://${MYSQL_HOST:127.0.0.1}:${MYSQL_PORT:3306}/${MYSQL_DB:openclaw}?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true"
})
@AutoConfigureMockMvc
class MemoryWriteRecallIT {

    private static final String FACT = "我对花生严重过敏，做饭不能用花生油";
    private static final String ALICE = "memory-e2e-alice";
    private static final String BOB = "memory-e2e-bob";
    private static final String TOKEN_ALICE = "memory-e2e-token-alice";
    private static final String TOKEN_BOB = "memory-e2e-token-bob";
    private static final String CHANNEL = "api";
    private static final List<String> SESSION_KEYS =
            List.of("memory-e2e-write", "memory-e2e-read", "memory-e2e-bob");
    private static final String MEMORY_BLOCK_PREFIX = "以下是检索到的长期记忆";
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final StubModelServer MODEL = startModel();

    @DynamicPropertySource
    static void stubModelEndpoints(DynamicPropertyRegistry registry) {
        for (String provider : List.of("primary", "qwen", "coding-plan", "deepseek", "volcengine-coding-plan")) {
            registry.add("springclaw.ai.providers." + provider + ".base-url", MODEL::baseUrl);
            registry.add("springclaw.ai.providers." + provider + ".api-key", () -> "stub-model-key");
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RedissonClient redissonClient;

    @Autowired
    @Qualifier("memoryExtractionExecutor")
    private TaskExecutor memoryExtractionExecutor;

    @MockitoBean
    private AuthService authService;

    @MockitoBean
    private AgentDecisionService agentDecisionService;

    @MockitoBean
    private EngineSelector engineSelector;

    @MockitoBean
    private ChatMessageProducer chatMessageProducer;

    @MockitoBean
    private AsyncChatResultStore asyncChatResultStore;

    @MockitoBean
    private AgentRunTraceService agentRunTraceService;

    @MockitoBean
    private ToolProposalCleanupTask toolProposalCleanupTask;

    private final List<ChatContext> engineContexts = new CopyOnWriteArrayList<>();

    static StubModelServer startModel() {
        try {
            return StubModelServer.start();
        } catch (IOException ex) {
            throw new IllegalStateException("cannot start stub model", ex);
        }
    }

    @AfterAll
    static void stopModel() {
        MODEL.close();
    }

    @BeforeEach
    void setUp() {
        clean();
        MODEL.reset();
        engineContexts.clear();

        stubUser(TOKEN_ALICE, ALICE);
        stubUser(TOKEN_BOB, BOB);

        when(agentDecisionService.decide(any(AgentDecisionRequest.class)))
                .thenReturn(new AgentDecision(
                        "general",
                        "basic_model",
                        List.of("web"),
                        "read",
                        false,
                        "memory write recall"
                ));

        AgentEngine engine = mock(AgentEngine.class);
        when(engine.name()).thenReturn("simplified");
        when(engine.execute(any(ChatContext.class), any())).thenAnswer(invocation -> {
            engineContexts.add(invocation.getArgument(0));
            return new ChatExecutionResult(
                    "observe",
                    "plan",
                    "action",
                    "好的，记住了。",
                    true
            );
        });
        when(engineSelector.select(any(ChatContext.class), any())).thenReturn(engine);
    }

    @Test
    void factStatedInOneTurnIsRecalledInANewSessionOfTheSameUserOnly() throws Exception {
        String writeRunId = send(TOKEN_ALICE, "memory-e2e-write", "请记住：" + FACT);
        awaitMemoryPipelineIdle();

        List<Map<String, Object>> written = activeSemanticMemories(ALICE);
        assertThat(written).hasSize(1);
        assertThat(written.get(0))
                .containsEntry("source_run_id", writeRunId)
                .extractingByKey("content")
                .asString()
                .contains(FACT);

        send(TOKEN_ALICE, "memory-e2e-read", "晚饭想做宫保鸡丁，我需要注意什么？");
        ChatContext rereadContext = lastEngineContext();
        assertThat(rereadContext.contextSnapshot().semanticRecallItems())
                .singleElement()
                .satisfies(item -> assertThat(item).contains(FACT));
        assertThat(memoryBlock(rereadContext))
                .startsWith(MEMORY_BLOCK_PREFIX)
                .contains("# 长期语义记忆")
                .contains(FACT);

        send(TOKEN_BOB, "memory-e2e-bob", "晚饭想做宫保鸡丁，我需要注意什么？");
        ChatContext bobContext = lastEngineContext();
        assertThat(bobContext.contextSnapshot().semanticRecallItems())
                .noneSatisfy(item -> assertThat(item).contains("花生"));
        assertThat(ledgerTexts(bobContext))
                .noneMatch(text -> text.contains("花生"));

        awaitMemoryPipelineIdle();
    }

    @Test
    void finishedTurnCostsOneExtractionCallAndLeavesNoReflectionMemory() throws Exception {
        send(TOKEN_ALICE, "memory-e2e-write", "请记住：" + FACT);
        awaitMemoryPipelineIdle();

        assertThat(modelCallKinds()).containsExactly(StubModelServer.Kind.EXTRACTION, StubModelServer.Kind.JUDGE);
        assertThat(memoryTypes(ALICE)).containsExactly("SEMANTIC");

        MODEL.reset();
        send(TOKEN_ALICE, "memory-e2e-read", "晚饭想做宫保鸡丁，我需要注意什么？");
        awaitMemoryPipelineIdle();

        assertThat(modelCallKinds()).containsExactly(StubModelServer.Kind.EXTRACTION);
        assertThat(memoryTypes(ALICE)).containsExactly("SEMANTIC");
    }

    private static List<StubModelServer.Kind> modelCallKinds() {
        return MODEL.requests().stream().map(StubModelServer.ModelRequest::kind).toList();
    }

    private List<String> memoryTypes(String userId) {
        return jdbcTemplate.queryForList(
                "SELECT memory_type FROM memory_record WHERE scope_id = ? AND deleted = 0",
                String.class,
                userId
        );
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

    private String send(String token, String sessionKey, String message) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/chat/send")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "sessionKey", sessionKey,
                                "message", message,
                                "channel", CHANNEL,
                                "responseMode", "agent"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data")
                .path("requestId")
                .asText();
    }

    private ChatContext lastEngineContext() {
        return engineContexts.get(engineContexts.size() - 1);
    }

    /** 等这一轮触发的后台记忆任务跑完:任务在 HTTP 响应返回前就已入队,池子空了就是做完了。 */
    private void awaitMemoryPipelineIdle() throws InterruptedException {
        ThreadPoolTaskExecutor executor = (ThreadPoolTaskExecutor) memoryExtractionExecutor;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (executor.getActiveCount() > 0 || executor.getQueueSize() > 0) {
            if (System.nanoTime() > deadline) {
                fail("后台记忆任务 20 秒内没有跑完");
            }
            Thread.sleep(20L);
        }
    }

    private List<Map<String, Object>> activeSemanticMemories(String userId) {
        return jdbcTemplate.queryForList("""
                SELECT content, source_run_id FROM memory_record
                WHERE scope_type = ? AND scope_id = ? AND memory_type = ? AND status = ? AND deleted = 0
                """, "USER", userId, "SEMANTIC", "ACTIVE");
    }

    private static String memoryBlock(ChatContext context) {
        if (context.messageLedger() == null) {
            return "";
        }
        return context.messageLedger().view().stream()
                .filter(message -> message.getMessageType() == MessageType.USER)
                .map(Message::getText)
                .filter(text -> text.startsWith(MEMORY_BLOCK_PREFIX))
                .findFirst()
                .orElse("");
    }

    private static List<String> ledgerTexts(ChatContext context) {
        if (context.messageLedger() == null) {
            return List.of();
        }
        return context.messageLedger().view().stream().map(Message::getText).toList();
    }

    private void clean() {
        jdbcTemplate.update("""
                DELETE FROM memory_index_outbox WHERE logical_memory_id IN
                (SELECT logical_memory_id FROM memory_record WHERE scope_id IN (?, ?))
                """, ALICE, BOB);
        jdbcTemplate.update("DELETE FROM memory_record WHERE scope_id IN (?, ?)", ALICE, BOB);
        jdbcTemplate.update("DELETE FROM message_event WHERE user_id IN (?, ?)", ALICE, BOB);
        jdbcTemplate.update("DELETE FROM agent_session WHERE user_id IN (?, ?)", ALICE, BOB);
        for (String userId : List.of(ALICE, BOB)) {
            for (String sessionKey : SESSION_KEYS) {
                MemoryScope scope = MemoryScope.from(SessionAccessClaim.personal(
                        SessionAccessClaim.AcceptanceOrigin.AUTHENTICATED_API,
                        CHANNEL,
                        sessionKey,
                        userId
                ));
                redissonClient.getKeys().delete(
                        "springclaw:memory:short-term:v2:" + scope.scopeType().name() + ":" + scope.scopeId() + ":order",
                        "springclaw:memory:short-term:v2:" + scope.scopeType().name() + ":" + scope.scopeId() + ":entry"
                );
            }
        }
        for (String sessionKey : SESSION_KEYS) {
            redissonClient.getKeys().delete(
                    "springclaw:guard:rate:" + sessionKey,
                    "springclaw:guard:lock:" + sessionKey
            );
        }
    }
}
