package com.springclaw.architecture;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.springclaw.config.mq.RabbitMQConfig;
import com.springclaw.domain.entity.AgentSession;
import com.springclaw.domain.entity.MemoryRecordEntity;
import com.springclaw.domain.entity.ToolInvocationProposalEntity;
import com.springclaw.runtime.bridge.DefaultRunLifecycleBridge;
import com.springclaw.runtime.bridge.RunExecutionDecisionProjector;
import com.springclaw.runtime.bridge.RunLifecycleObserver;
import com.springclaw.runtime.bridge.RollbackRunContextAdapter;
import com.springclaw.runtime.bridge.RunResultProjector;
import com.springclaw.runtime.contract.SessionAccessClaim;
import com.springclaw.runtime.lifecycle.InMemoryRunLifecycleStore;
import com.springclaw.runtime.lifecycle.MySqlRunLifecycleStore;
import com.springclaw.runtime.lifecycle.RunAcceptance;
import com.springclaw.runtime.lifecycle.RunCoordinator;
import com.springclaw.service.agent.AgentDecision;
import com.springclaw.service.agent.AgentRunTraceService;
import com.springclaw.service.ai.AiProviderService;
import com.springclaw.service.chat.async.AsyncChatResultStore;
import com.springclaw.service.chat.async.AsyncChatRequestMessage;
import com.springclaw.service.chat.impl.ChatContext;
import com.springclaw.service.chat.impl.ChatExecutionResult;
import com.springclaw.service.context.AssembledContext;
import com.springclaw.service.context.ContextInjection;
import com.springclaw.service.event.MessageEventService;
import com.springclaw.service.memory.store.RedisShortTermMemoryStore;
import com.springclaw.service.proposal.ToolInvocationSnapshot;
import com.springclaw.service.proposal.ToolInvocationSnapshotService;
import com.springclaw.service.workspace.GitOperations;
import com.springclaw.service.workspace.PathNormalizer;
import com.springclaw.service.workspace.ToolExecutionResultSerializer;
import com.springclaw.testsupport.UpgradeBaseline;
import com.springclaw.tool.runtime.impl.MessageEventToolAuditService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RBucket;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 换栈护栏:各种会写进 MySQL、Redis、RabbitMQ 的 JSON,升级前长什么样。升级后逐条比对({@link UpgradeBaseline}),
 * 读回的字段还要等于 {@link PersistedJsonFixtures} 里的期望值。
 */
class PersistedJsonShapeBaselineTest {

    /**
     * 升级前后必须一致:{@code argumentsHash} 是拿 toolName、toolsetId 与 argumentsCanonicalJson 拼起来算的 SHA-256,
     * 用户确认工具调用时靠它复算比对。Jackson 3 默认开启的属性字母序(SORT_PROPERTIES_ALPHABETICALLY)只作用于
     * getter/setter bean;record 的属性全是 creator 属性,仍按声明序输出(Map 保持插入序),所以 ProbeArgs 的 JSON
     * 与这个哈希升级前后都不变。ProbeArgs 的字段故意不按字母序:字母序一旦真的生效,这个字面量会立刻对不上。
     */
    private static final String EXPECTED_ARGUMENTS_HASH =
            "6f23e31523585c219f08bad7f77bbbe7ccb29940ce09f7bc4b6fd3dff60d1be7";

    private static final ObjectMapper MAPPER = UpgradeBaseline.newMapper();

    @Test
    void toolAuditPayloadShapeStaysReadable() {
        PersistedJsonFixtures.ToolAuditInput input = PersistedJsonFixtures.toolAuditPayloadInput();
        MessageEventService messageEventService = mock(MessageEventService.class);
        MessageEventToolAuditService service = new MessageEventToolAuditService(
                messageEventService, mock(AgentRunTraceService.class), null, UpgradeBaseline.newMapper());

        service.recordInvoke(input.toolName(), input.status(), input.detail(), input.context());

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(messageEventService).recordSingle(
                eq("s1"), eq("api"), eq("u1"), eq("SYSTEM"), eq("TOOL"), content.capture(), eq("req-1"));
        assertReadableAs(content.getValue(), PersistedJsonFixtures.toolAuditPayloadExpected());
        UpgradeBaseline.assertEqualsToBaseline("tool-audit-payload", UpgradeBaseline.canonicalJson(content.getValue()));
    }

    @Test
    void toolInvocationSnapshotShapeStaysStable() throws Exception {
        PersistedJsonFixtures.SnapshotInput input = PersistedJsonFixtures.toolInvocationSnapshotInput();
        GitOperations git = mockGit(tmpRoot(), "abc1234", List.of());
        ToolInvocationSnapshotService service =
                new ToolInvocationSnapshotService(new PathNormalizer(), git);

        ToolInvocationSnapshot snapshot =
                service.capture(input.toolName(), input.toolsetId(), input.args(), input.riskLevel());

        assertThat(snapshot.argumentsCanonicalJson())
                .isEqualTo(PersistedJsonFixtures.toolInvocationSnapshotExpected());
        assertThat(snapshot.argumentsHash()).isEqualTo(EXPECTED_ARGUMENTS_HASH);
        UpgradeBaseline.assertEqualsToBaseline("tool-invocation-snapshot",
                UpgradeBaseline.canonicalJson(snapshot.argumentsCanonicalJson()));
    }

    @Test
    void toolProposalListEncodesTheSameWay() {
        String json = ToolInvocationProposalEntity.encodeList(PersistedJsonFixtures.toolProposalListInput());

        assertThat(ToolInvocationProposalEntity.decodeList(json))
                .isEqualTo(PersistedJsonFixtures.toolProposalListExpected());
        UpgradeBaseline.assertEqualsToBaseline("tool-proposal-list", UpgradeBaseline.canonicalJson(json));
    }

    @Test
    void memoryRecordTagsEncodeTheSameWay() {
        String json = MemoryRecordEntity.encodeList(PersistedJsonFixtures.memoryRecordTagsInput());

        assertThat(MemoryRecordEntity.decodeList(json))
                .isEqualTo(PersistedJsonFixtures.memoryRecordTagsExpected());
        UpgradeBaseline.assertEqualsToBaseline("memory-record-tags", UpgradeBaseline.canonicalJson(json));
    }

    @Test
    void asyncChatResultShapeStaysReadable() throws Exception {
        PersistedJsonFixtures.AsyncChatResultInput input = PersistedJsonFixtures.asyncChatResultInput();
        String requestId = input.message().requestId();
        InMemoryRunLifecycleStore runStore = new InMemoryRunLifecycleStore();
        advanceToDegraded(runStore, requestId);
        RedissonClient redisson = mock(RedissonClient.class);
        @SuppressWarnings("unchecked")
        RBucket<String> bucket = mock(RBucket.class);
        when(redisson.<String>getBucket("results:" + requestId)).thenReturn(bucket);
        AsyncChatResultStore resultStore = new AsyncChatResultStore(
                providerOf(redisson), UpgradeBaseline.newMapper(), runStore, "results:", 24);

        resultStore.markCompleted(input.message(), input.answer(), input.model());

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(bucket).set(json.capture(), eq(24L), eq(TimeUnit.HOURS));
        assertReadableAs(json.getValue(), PersistedJsonFixtures.asyncChatResultExpected());
        UpgradeBaseline.assertEqualsToBaseline("async-chat-result", UpgradeBaseline.canonicalJson(
                withNumberPlaceholder(json.getValue(), "completedAt", PersistedJsonFixtures.COMPLETED_AT_PLACEHOLDER)));
    }

    @Test
    void runStateAndRunEventShapeStayReadable() throws Exception {
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        when(jdbcTemplate.query(anyString(), any(ResultSetExtractor.class), any(Object[].class)))
                .thenReturn(Optional.empty());
        MySqlRunLifecycleStore store = new MySqlRunLifecycleStore(jdbcTemplate, UpgradeBaseline.newMapper());

        store.create(PersistedJsonFixtures.runStateInput(), PersistedJsonFixtures.runEventInput());

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate, times(2)).update(sql.capture(), args.capture());
        // event_json 在 runtime_run_event INSERT 的绑定值里下标为 8,state_json 在 runtime_run_state INSERT 里下标为 10
        String eventJson = jsonColumn(sql, args, "runtime_run_event", 8);
        String stateJson = jsonColumn(sql, args, "runtime_run_state", 10);
        assertReadableAs(stateJson, PersistedJsonFixtures.runStateExpected());
        assertReadableAs(eventJson, PersistedJsonFixtures.runEventExpected());
        UpgradeBaseline.assertEqualsToBaseline("run-state", UpgradeBaseline.canonicalJson(stateJson));
        UpgradeBaseline.assertEqualsToBaseline("run-event", UpgradeBaseline.canonicalJson(
                withTextPlaceholder(eventJson, "eventId", PersistedJsonFixtures.EVENT_ID_PLACEHOLDER)));
    }

    @Test
    void workspaceToolResultShapeStaysReadable() {
        PersistedJsonFixtures.WorkspaceToolResultInput input = PersistedJsonFixtures.workspaceToolResultInput();
        ToolExecutionResultSerializer serializer = new ToolExecutionResultSerializer(UpgradeBaseline.newMapper());

        String json = serializer.serialize(input.proposal(), input.result(), input.fencingToken(),
                input.commitSha(), input.changedFiles(), input.noOp());

        assertReadableAs(json, PersistedJsonFixtures.workspaceToolResultExpected());
        UpgradeBaseline.assertEqualsToBaseline("workspace-tool-result", UpgradeBaseline.canonicalJson(json));
    }

    @Test
    void redisShortTermMemoryShapeStaysReadable() {
        PersistedJsonFixtures.ShortTermMemoryInput input = PersistedJsonFixtures.redisShortTermMemoryInput();
        RedissonClient redisson = mock(RedissonClient.class);
        RScript script = mock(RScript.class);
        when(redisson.getScript(StringCodec.INSTANCE)).thenReturn(script);
        RedisShortTermMemoryStore store = new RedisShortTermMemoryStore(redisson, 40, 3600);

        store.append(input.scope(), input.entry());

        ArgumentCaptor<Object[]> argv = ArgumentCaptor.forClass(Object[].class);
        verify(script).eval(eq(RScript.Mode.READ_WRITE), any(String.class), eq(RScript.ReturnType.INTEGER),
                any(List.class), argv.capture());
        // ARGV 依次是 score、eventKey、payload、maxEntries、ttlSeconds;载荷是第 3 个
        String payload = (String) argv.getValue()[2];
        assertReadableAs(payload, PersistedJsonFixtures.redisShortTermMemoryExpected());
        UpgradeBaseline.assertEqualsToBaseline("redis-short-term-memory", UpgradeBaseline.canonicalJson(payload));
    }

    @Test
    void rabbitAsyncMessagesKeepHeadersAndBody() {
        MessageConverter converter = new RabbitMQConfig().rabbitMessageConverter();

        Message request = converter.toMessage(
                PersistedJsonFixtures.rabbitMessageAsyncRequestInput(), new MessageProperties());
        Message result = converter.toMessage(
                PersistedJsonFixtures.rabbitMessageAsyncResultInput(), new MessageProperties());

        assertReadableAs(body(request), PersistedJsonFixtures.rabbitMessageAsyncRequestExpected());
        assertReadableAs(body(result), PersistedJsonFixtures.rabbitMessageAsyncResultExpected());
        UpgradeBaseline.assertEqualsToBaseline("rabbit-message-async-request",
                UpgradeBaseline.canonicalJson(wireForm(request)));
        UpgradeBaseline.assertEqualsToBaseline("rabbit-message-async-result",
                UpgradeBaseline.canonicalJson(wireForm(result)));
    }

    // ---- 读回与占位 ----

    /** 读回后与期望值逐字段比对:两边都取 canonicalJson,数字、枚举与时间的写法差异不影响比较。 */
    private static void assertReadableAs(String json, Map<String, Object> expected) {
        JsonNode node = readTree(json);
        expected.forEach((field, value) -> {
            assertThat(node.has(field)).as("字段 " + field).isTrue();
            assertThat(UpgradeBaseline.canonicalJson(node.get(field).toString()))
                    .as(field).isEqualTo(UpgradeBaseline.canonicalJson(value));
        });
    }

    private static JsonNode readTree(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception ex) {
            throw new IllegalStateException("不是合法 JSON: " + json, ex);
        }
    }

    /**
     * 把随运行变化的数字字段换成固定占位数字。只替换同类型的值:原值不是数字(例如新栈把它写成了字符串)就原样保留,
     * 让比对失败——占位符不能把「数字变成字符串」这类变化盖掉。下面 {@link #withTextPlaceholder} 同理。
     */
    private static String withNumberPlaceholder(String json, String field, long placeholder) {
        ObjectNode node = (ObjectNode) readTree(json);
        if (node.path(field).isNumber()) {
            node.put(field, placeholder);
        }
        return node.toString();
    }

    private static String withTextPlaceholder(String json, String field, String placeholder) {
        ObjectNode node = (ObjectNode) readTree(json);
        if (node.path(field).isTextual()) {
            node.put(field, placeholder);
        }
        return node.toString();
    }

    /**
     * RabbitMQ 线格式:头映射 + contentType + 体字符串。contentType 是转换器设在 MessageProperties 上的,
     * 不在 headers 里;消费端的转换器靠它判断认不认这条消息,所以单独记一项(没设就照记 null)。
     */
    private static Map<String, Object> wireForm(Message message) {
        Map<String, Object> form = new LinkedHashMap<>();
        form.put("headers", message.getMessageProperties().getHeaders());
        form.put("contentType", message.getMessageProperties().getContentType());
        form.put("body", body(message));
        return form;
    }

    private static String body(Message message) {
        return new String(message.getBody(), StandardCharsets.UTF_8);
    }

    /** 两次 INSERT 里找到写 {@code table} 的那一次,取它下标为 {@code index}(从 0 起)的绑定值。 */
    private static String jsonColumn(ArgumentCaptor<String> sql, ArgumentCaptor<Object[]> args,
                                     String table, int index) {
        List<String> statements = sql.getAllValues();
        for (int i = 0; i < statements.size(); i++) {
            if (statements.get(i).contains(table)) {
                return (String) args.getAllValues().get(i)[index];
            }
        }
        throw new AssertionError("没有找到写 " + table + " 的语句: " + statements);
    }

    // ---- 夹具:照抄各入口的现有测试 ----

    @SuppressWarnings("unchecked")
    private static ObjectProvider<RedissonClient> providerOf(RedissonClient client) {
        ObjectProvider<RedissonClient> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(client);
        return provider;
    }

    // 照抄 ToolInvocationSnapshotServiceTest 的 tmpRoot / mockGit
    private static Path tmpRoot() throws Exception {
        Path p = Files.createTempDirectory("sc-baseline-snapshot");
        p.toFile().deleteOnExit();
        return p.toAbsolutePath().normalize();
    }

    private static GitOperations mockGit(Path root, String head, List<String> dirty) {
        GitOperations git = mock(GitOperations.class);
        when(git.workspaceRoot()).thenReturn(root);
        when(git.headSha()).thenReturn(head);
        when(git.statusNameOnly()).thenReturn(dirty);
        return git;
    }

    // 照抄 AsyncChatResultStoreProjectionTest:markCompleted 要求 canonical run 已是 COMPLETED / DEGRADED
    private static final Instant T0 = Instant.parse("2026-06-22T00:00:00Z");

    private static void advanceToDegraded(InMemoryRunLifecycleStore store, String runId) {
        RunCoordinator coordinator = new RunCoordinator(store);
        acceptRun(coordinator, runId);
        RunLifecycleObserver observer = new RunLifecycleObserver(
                new DefaultRunLifecycleBridge(coordinator),
                new RollbackRunContextAdapter(),
                new RunExecutionDecisionProjector(),
                new RunResultProjector(),
                false
        );
        ChatContext context = context(runId);
        ChatExecutionResult result = new ChatExecutionResult("observe", "plan", "action", "reflect", true);
        observer.contextAndDecisionObserved(context, T0.plusSeconds(1));
        observer.executionStarted(context, "simplified", T0.plusSeconds(2));
        observer.resultReturned(context, result, "legacy answer", T0.plusSeconds(3));
    }

    private static void acceptRun(RunCoordinator coordinator, String runId) {
        coordinator.accept(new RunAcceptance(
                runId, "session", "api", "user",
                SessionAccessClaim.personal(
                        SessionAccessClaim.AcceptanceOrigin.AUTHENTICATED_API,
                        "api", "session", "user"),
                "USER", "hello", "agent",
                T0, T0.plus(Duration.ofMinutes(30)),
                null
        ));
    }

    private static ChatContext context(String runId) {
        AgentSession session = new AgentSession();
        session.setSessionKey("session");
        session.setUserId("user");
        session.setChannel("api");
        AssembledContext assembled = new AssembledContext(
                "session", "api", "user", "effective",
                "short-term", "semantic", "observe-prompt");
        return new ChatContext(
                session, "api", "user", "USER", "hello", "effective",
                runId, "system", assembled,
                new AiProviderService.ActiveChatClient("provider", "model", "https://example.test", null, true, ""),
                "simplified", "legacy routing", "agent", "general",
                new AgentDecision("general", "agent_tools", List.of("web"), "read", false, "legacy decision"),
                new ContextInjection("observe-prompt", "", "",
                        Map.of("contextSummary", assembled.sourceSummary()))
        );
    }
}
