package com.springclaw.architecture;

import com.springclaw.controller.ChatController;
import com.springclaw.dto.chat.ChatResponse;
import com.springclaw.runtime.bridge.RunLifecycleBridge;
import com.springclaw.runtime.control.RunControlService;
import com.springclaw.runtime.history.ConversationHistoryDeriver;
import com.springclaw.runtime.history.ConversationTurn;
import com.springclaw.runtime.identity.RunIdentityFactory;
import com.springclaw.service.agent.AgentActionProposalService;
import com.springclaw.service.agent.AgentRunTraceService;
import com.springclaw.service.ai.AiProviderService;
import com.springclaw.service.auth.AuthService;
import com.springclaw.service.chat.AcceptedChatCommand;
import com.springclaw.service.chat.ChatService;
import com.springclaw.service.chat.async.AsyncChatResultPayload;
import com.springclaw.service.chat.async.AsyncChatResultStore;
import com.springclaw.service.chat.async.ChatMessageProducer;
import com.springclaw.service.event.MessageEventService;
import com.springclaw.testsupport.UpgradeBaseline;
import com.springclaw.web.auth.RequestUserContext;
import com.springclaw.web.auth.RequestUserContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 换栈护栏:四个聊天接口 HTTP 响应体的形状,升级前长什么样。升级后逐条比对({@link UpgradeBaseline})。
 * standalone MockMvc 不注册拦截器,所以不经过 AuthService.authenticateToken;登录用户直接放进 RequestUserContextHolder,
 * 请求上下文里有角色码,resolveRoleByUserId 不会被调到。
 */
class ChatHttpShapeBaselineTest {

    private static final String RUN_ID = "r-1";
    private static final String USER_ID = "u-1";

    private static final String CHAT_REQUEST = """
            {"sessionKey": "s-1", "message": "hi", "channel": "api", "responseMode": "agent"}
            """;

    private AsyncChatResultStore asyncChatResultStore;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        RunIdentityFactory runIdentityFactory = mock(RunIdentityFactory.class);
        when(runIdentityFactory.create()).thenReturn(RUN_ID);
        ChatService chatService = mock(ChatService.class);
        when(chatService.chat(any(AcceptedChatCommand.class)))
                .thenReturn(new ChatResponse(RUN_ID, "s-1", "固定回答", "m-a", 1L));
        asyncChatResultStore = mock(AsyncChatResultStore.class);
        ChatController controller = new ChatController(
                chatService,
                mock(ChatMessageProducer.class),
                asyncChatResultStore,
                mock(MessageEventService.class),
                mock(AiProviderService.class),
                mock(AgentActionProposalService.class),
                mock(AgentRunTraceService.class),
                runIdentityFactory,
                mock(AuthService.class),
                mock(RunLifecycleBridge.class));
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
        RequestUserContextHolder.set(new RequestUserContext(
                USER_ID,
                "USER",
                System.currentTimeMillis() + 60_000
        ));
    }

    @AfterEach
    void clearRequestContext() {
        RequestUserContextHolder.clear();
    }

    @Test
    void sendKeepsApiResponseEnvelope() throws Exception {
        String body = body(mockMvc.perform(post("/api/chat/send")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CHAT_REQUEST))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn());

        UpgradeBaseline.assertShapeEqualsToBaseline("http-chat-send", body);
    }

    @Test
    void asyncAcceptKeepsItsShape() throws Exception {
        String body = body(mockMvc.perform(post("/api/chat/async")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CHAT_REQUEST))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andReturn());

        UpgradeBaseline.assertShapeEqualsToBaseline("http-chat-async-accepted", body);
    }

    @Test
    void asyncPollKeepsHitAndMissShapes() throws Exception {
        // 未命中的体里 data 是显式的 null,前端若依赖它与「缺省」的区别,升级后靠这份基线抓
        String miss = body(mockMvc.perform(get("/api/chat/async/" + RUN_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(40404))
                .andExpect(jsonPath("$.message").value("未找到异步结果: r-1"))
                .andReturn());

        UpgradeBaseline.assertShapeEqualsToBaseline("http-chat-async-result-miss", miss);

        when(asyncChatResultStore.find(RUN_ID, USER_ID)).thenReturn(new AsyncChatResultPayload(
                RUN_ID,
                "COMPLETED",
                "s-1",
                "api",
                "固定回答",
                "m-a",
                1L,
                2L,
                "",
                USER_ID
        ));

        String body = body(mockMvc.perform(get("/api/chat/async/" + RUN_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn());

        UpgradeBaseline.assertShapeEqualsToBaseline("http-chat-async-result", body);
    }

    @Test
    void historyKeepsItsShape() throws Exception {
        // 不打桩 messageEventService:countSessionEvents 默认 0、listSessionEvents 默认空列表,走的是「会话没有历史」这条路径
        String body = body(mockMvc.perform(get("/api/chat/history").param("sessionKey", "s-1"))
                .andExpect(status().isOk())
                .andReturn());

        UpgradeBaseline.assertShapeEqualsToBaseline("http-chat-history", body);
    }

    @Test
    void historyMessageKeepsItsShape() throws Exception {
        // 生产默认走 canonical 派生(application.yml: conversation-history-source=canonical),setUp 里的 10 参构造器
        // 把它写死成 message-event、到不了 turnToHistoryMessage,所以这个用例用 13 参构造器另建控制器
        ConversationHistoryDeriver deriver = mock(ConversationHistoryDeriver.class);
        when(deriver.deriveFull("s-1", 80)).thenReturn(List.of(new ConversationTurn(
                ConversationTurn.Role.USER,
                "hi",
                "run-1",
                "api",
                USER_ID,
                Instant.ofEpochMilli(1_700_000_000_000L),
                ConversationTurn.Source.CANONICAL
        )));
        ChatController controller = new ChatController(
                mock(ChatService.class),
                mock(ChatMessageProducer.class),
                mock(AsyncChatResultStore.class),
                mock(MessageEventService.class),
                mock(AiProviderService.class),
                mock(AgentActionProposalService.class),
                mock(AgentRunTraceService.class),
                mock(RunIdentityFactory.class),
                mock(AuthService.class),
                mock(RunLifecycleBridge.class),
                deriver,
                mock(RunControlService.class),
                "canonical");
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        String body = body(mvc.perform(get("/api/chat/history").param("sessionKey", "s-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn());

        UpgradeBaseline.assertShapeEqualsToBaseline("http-chat-history-message", body);
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
