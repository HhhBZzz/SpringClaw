package com.springclaw.architecture;

import com.springclaw.runtime.contract.AgentParadigm;
import com.springclaw.runtime.contract.RunEvent;
import com.springclaw.runtime.contract.RunEventType;
import com.springclaw.runtime.contract.RunState;
import com.springclaw.runtime.contract.RunStatus;
import com.springclaw.runtime.contract.SessionAccessClaim;
import com.springclaw.runtime.memory.contract.MemoryScope;
import com.springclaw.runtime.memory.contract.ShortTermMemoryEntry;
import com.springclaw.service.chat.async.AsyncChatRequestMessage;
import com.springclaw.service.chat.async.AsyncChatResultPayload;
import com.springclaw.service.proposal.ToolInvocationProposal;
import com.springclaw.service.proposal.ToolInvocationProposalStatus;
import com.springclaw.tool.runtime.ToolExecutionContext;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 持久化 JSON 形状基线的固定输入与期望值。只放数据:不 import Jackson 与 Spring AI 的类型,
 * Task 17 的互读测试把它原样拷到旧代码里用。
 *
 * <p>占位规则——随时间或随机变化的值在记基线之前换成固定占位符,但只替换同类型的值:
 * 原值的类型与占位符不同就原样保留(那样比对会失败,占位符不会把「数字变成字符串」这类变化盖掉)。
 * <ul>
 *   <li>{@link #COMPLETED_AT_PLACEHOLDER}(数字):{@code async-chat-result} 的 {@code completedAt}
 *       ({@code AsyncChatResultStore.markCompleted} 取的是当前时间;读回来是 {@code Long},
 *       所以占位符必须是数字,基线文件的内容才能被生产读路径原样读回);</li>
 *   <li>{@link #EVENT_ID_PLACEHOLDER}(文本):{@code run-event} 的 {@code eventId}
 *       ({@code MySqlRunLifecycleStore} 给每条事件现生成随机 ID)。</li>
 * </ul>
 * 被占位的字段不出现在期望值里。
 *
 * <p>{@code …Expected()} 放的是读回之后应当得到的东西:对象 JSON 给字段名到值的映射,
 * 列表 JSON 给元素列表;枚举与时间给 Java 值而不是字符串,比对时两边取同一种写法即可。
 */
final class PersistedJsonFixtures {

    static final long COMPLETED_AT_PLACEHOLDER = 0L;
    static final String EVENT_ID_PLACEHOLDER = "<uuid>";

    /**
     * 字段故意不按字母序。Jackson 3 默认开启的属性字母序只作用于 getter/setter bean;record 的属性全是 creator 属性,
     * 仍按声明序输出(Map 保持插入序),所以这个入参的 JSON 与哈希升级前后都不变。字段不按字母序仍然有意义:
     * 字母序一旦真的对 record 生效,这份基线会立刻显形。
     */
    record ProbeArgs(String zeta, int alpha) {
    }

    private PersistedJsonFixtures() {
    }

    // ---- tool-audit-payload ----

    record ToolAuditInput(String toolName, String status, String detail, ToolExecutionContext context) {
    }

    static ToolAuditInput toolAuditPayloadInput() {
        return new ToolAuditInput(
                "WeatherToolPack.currentWeather", "SUCCESS", "北京晴 28C",
                new ToolExecutionContext("s1", "api", "u1", "req-1", "ACT-1"));
    }

    /** 没有 CapabilityRegistry 时 toolset 回退成工具类名前缀。 */
    static Map<String, Object> toolAuditPayloadExpected() {
        return Map.ofEntries(
                Map.entry("schema", "springclaw.tool-audit.v1"),
                Map.entry("eventType", "tool.invoke"),
                Map.entry("toolName", "WeatherToolPack.currentWeather"),
                Map.entry("toolset", "WeatherToolPack"),
                Map.entry("status", "SUCCESS"),
                Map.entry("normalizedStatus", "success"),
                Map.entry("phase", "ACT-1"),
                Map.entry("detail", "北京晴 28C"),
                Map.entry("summary",
                        "tool=WeatherToolPack.currentWeather, status=SUCCESS, phase=ACT-1, detail=北京晴 28C"),
                Map.entry("sessionKey", "s1"),
                Map.entry("channel", "api"),
                Map.entry("userId", "u1"),
                Map.entry("requestId", "req-1")
        );
    }

    // ---- tool-invocation-snapshot ----

    record SnapshotInput(String toolName, String toolsetId, Object[] args, String riskLevel) {
    }

    static SnapshotInput toolInvocationSnapshotInput() {
        return new SnapshotInput(
                "tool", "toolset",
                new Object[]{new ProbeArgs("z", 1), Map.of("b", 1, "a", "x"), "str"},
                "low");
    }

    /** {@code capture} 返回的 {@code argumentsCanonicalJson} 原文:入参列表,Map 键按字典序,record 字段按声明序。 */
    static String toolInvocationSnapshotExpected() {
        return "[{\"zeta\":\"z\",\"alpha\":1},{\"a\":\"x\",\"b\":1},\"str\"]";
    }

    // ---- tool-proposal-list ----

    static List<String> toolProposalListInput() {
        return List.of("src/A.java", "docs/笔记.md", "with \"quote\" and \\ backslash");
    }

    /** 读回应当得到原列表。 */
    static List<String> toolProposalListExpected() {
        return toolProposalListInput();
    }

    // ---- memory-record-tags ----

    static List<String> memoryRecordTagsInput() {
        return List.of("workflow", "terminal-reflection", "偏好");
    }

    /** 读回应当得到原列表。 */
    static List<String> memoryRecordTagsExpected() {
        return memoryRecordTagsInput();
    }

    // ---- async-chat-result ----

    record AsyncChatResultInput(AsyncChatRequestMessage message, String answer, String model) {
    }

    static AsyncChatResultInput asyncChatResultInput() {
        return new AsyncChatResultInput(
                new AsyncChatRequestMessage(
                        "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "session", "user", "hello", "api",
                        100L, "agent", null),
                "answer", "model");
    }

    /** {@code markCompleted} 在 canonical run 为 COMPLETED/DEGRADED 时写出的载荷;{@code completedAt} 被 {@link #COMPLETED_AT_PLACEHOLDER} 占位。 */
    static Map<String, Object> asyncChatResultExpected() {
        return Map.of(
                "requestId", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "status", "COMPLETED",
                "sessionKey", "session",
                "channel", "api",
                "answer", "answer",
                "model", "model",
                "createdAt", 100L,
                "errorMessage", "",
                "userId", "user"
        );
    }

    // ---- run-state / run-event ----

    private static final Instant ACCEPTED_AT = Instant.parse("2026-06-19T00:00:00Z");
    private static final String RUN_ID = "run-1";

    /** 刚被接受的 run:与 {@code RunCoordinator.accept} 写进库里的那一对相同。 */
    private record RunCreation(RunState state, RunEvent.Draft event) {
    }

    static RunState runStateInput() {
        return runCreation().state();
    }

    static RunEvent.Draft runEventInput() {
        return runCreation().event();
    }

    private static RunCreation runCreation() {
        RunState state = new RunState(
                RUN_ID, RUN_ID, 0, RunStatus.CREATED,
                "session-1", "web", "user-1",
                SessionAccessClaim.personal(
                        SessionAccessClaim.AcceptanceOrigin.AUTHENTICATED_API,
                        "web", "session-1", "user-1"),
                "USER", "hello", "agent",
                ACCEPTED_AT, null, ACCEPTED_AT, null, ACCEPTED_AT.plusSeconds(30),
                null, null, "", 1, "", List.of(), null, null, Map.of(), null, null);
        RunEvent.Draft event = new RunEvent.Draft(
                RUN_ID, RunEventType.RUN_CREATED, "lifecycle", RunStatus.CREATED, ACCEPTED_AT, 0,
                "springclaw.runtime.lifecycle.v1", "{}", null, RUN_ID, null);
        return new RunCreation(state, event);
    }

    static Map<String, Object> runStateExpected() {
        return Map.ofEntries(
                Map.entry("runId", RUN_ID),
                Map.entry("requestId", RUN_ID),
                Map.entry("revision", 0L),
                Map.entry("status", RunStatus.CREATED),
                Map.entry("sessionKey", "session-1"),
                Map.entry("channel", "web"),
                Map.entry("userId", "user-1"),
                Map.entry("roleCodeAtAcceptance", "USER"),
                Map.entry("originalMessage", "hello"),
                Map.entry("responseMode", "agent"),
                Map.entry("acceptedAt", ACCEPTED_AT),
                Map.entry("updatedAt", ACCEPTED_AT),
                Map.entry("deadlineAt", ACCEPTED_AT.plusSeconds(30)),
                Map.entry("attempt", 1)
        );
    }

    /** 刚被接受时的事件;{@code eventId} 被 {@link #EVENT_ID_PLACEHOLDER} 占位。 */
    static Map<String, Object> runEventExpected() {
        return Map.ofEntries(
                Map.entry("runId", RUN_ID),
                Map.entry("sequence", 1L),
                Map.entry("eventType", RunEventType.RUN_CREATED),
                Map.entry("stage", "lifecycle"),
                Map.entry("status", RunStatus.CREATED),
                Map.entry("timestamp", ACCEPTED_AT),
                Map.entry("durationMs", 0L),
                Map.entry("payloadSchema", "springclaw.runtime.lifecycle.v1"),
                Map.entry("payload", "{}"),
                Map.entry("correlationId", RUN_ID)
        );
    }

    // ---- workspace-tool-result ----

    record WorkspaceToolResultInput(ToolInvocationProposal proposal,
                                    Object result,
                                    long fencingToken,
                                    String commitSha,
                                    List<String> changedFiles,
                                    boolean noOp) {
    }

    static WorkspaceToolResultInput workspaceToolResultInput() {
        LocalDateTime at = LocalDateTime.parse("2026-06-19T00:00:00");
        ToolInvocationProposal proposal = new ToolInvocationProposal(
                null, "tip-result-1", "req-1", "run-1",
                "session-A", "user-1", "USER",
                "WorkspaceEditToolPack.workspaceWriteFile", "workspace",
                "[]", "deadbeef",
                "write", List.of("src/A.java"), "preview",
                false, List.of(),
                ToolInvocationProposalStatus.EXECUTING, 0,
                null, null, null,
                "abc1234", null, null, List.of(),
                null, null,
                at, at, at.plusMinutes(15));
        // resultType 记的是入参的类名:用 LinkedHashMap,不把 JDK 内部类名(Map.of 是 ImmutableCollections$MapN)记进基线
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("written", true);
        result.put("bytes", 12);
        return new WorkspaceToolResultInput(
                proposal, result,
                7L, "def5678", List.of("src/A.java"), false);
    }

    static Map<String, Object> workspaceToolResultExpected() {
        return Map.ofEntries(
                Map.entry("schema", "springclaw.tool-execution-result.v1"),
                Map.entry("proposalId", "tip-result-1"),
                Map.entry("toolName", "WorkspaceEditToolPack.workspaceWriteFile"),
                Map.entry("success", true),
                Map.entry("fencingToken", 7L),
                Map.entry("noOp", false),
                Map.entry("gitCommitSha", "def5678"),
                Map.entry("changedFiles", List.of("src/A.java")),
                Map.entry("result", Map.of("written", true, "bytes", 12)),
                Map.entry("resultTruncated", false)
        );
    }

    // ---- redis-short-term-memory ----

    record ShortTermMemoryInput(MemoryScope scope, ShortTermMemoryEntry entry) {
    }

    static ShortTermMemoryInput redisShortTermMemoryInput() {
        return new ShortTermMemoryInput(
                MemoryScope.from(SessionAccessClaim.personal(
                        SessionAccessClaim.AcceptanceOrigin.AUTHENTICATED_API,
                        "api", "session-1", "alice")),
                new ShortTermMemoryEntry(
                        10L, "event-10", "req-1", "USER", "alice", "content-10",
                        Instant.parse("2026-06-23T00:00:00Z")));
    }

    static Map<String, Object> redisShortTermMemoryExpected() {
        return Map.of(
                "eventId", 10L,
                "eventKey", "event-10",
                "requestId", "req-1",
                "role", "USER",
                "userId", "alice",
                "content", "content-10",
                "occurredAt", Instant.parse("2026-06-23T00:00:00Z")
        );
    }

    // ---- rabbit-message-async-request / rabbit-message-async-result ----

    static AsyncChatRequestMessage rabbitMessageAsyncRequestInput() {
        return new AsyncChatRequestMessage(
                "req-rabbit", "session-1", "user-1", "你好 \"quote\"", "api",
                1_700_000_000_000L, "simplified", AgentParadigm.SINGLE_TURN);
    }

    static Map<String, Object> rabbitMessageAsyncRequestExpected() {
        return Map.of(
                "requestId", "req-rabbit",
                "sessionKey", "session-1",
                "userId", "user-1",
                "message", "你好 \"quote\"",
                "channel", "api",
                "createdAt", 1_700_000_000_000L,
                "responseMode", "simplified",
                "paradigm", AgentParadigm.SINGLE_TURN
        );
    }

    static AsyncChatResultPayload rabbitMessageAsyncResultInput() {
        return new AsyncChatResultPayload(
                "req-rabbit", "COMPLETED", "session-1", "api", "answer", "model",
                1_700_000_000_000L, 1_700_000_000_001L, "", "user-1");
    }

    static Map<String, Object> rabbitMessageAsyncResultExpected() {
        return Map.of(
                "requestId", "req-rabbit",
                "status", "COMPLETED",
                "sessionKey", "session-1",
                "channel", "api",
                "answer", "answer",
                "model", "model",
                "createdAt", 1_700_000_000_000L,
                "completedAt", 1_700_000_000_001L,
                "errorMessage", "",
                "userId", "user-1"
        );
    }
}
