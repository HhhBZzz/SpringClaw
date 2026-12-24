package com.springclaw.controller;

import com.springclaw.common.exception.BusinessException;
import com.springclaw.common.response.ApiResponse;
import com.springclaw.runtime.bridge.RunLifecycleBridge;
import com.springclaw.runtime.control.RunControlService;
import com.springclaw.runtime.history.ConversationHistoryDeriver;
import com.springclaw.runtime.identity.DefaultRunIdentityFactory;
import com.springclaw.service.agent.AgentActionProposalService;
import com.springclaw.service.agent.AgentRunTraceService;
import com.springclaw.service.ai.AiProviderService;
import com.springclaw.service.auth.AuthService;
import com.springclaw.service.chat.ChatService;
import com.springclaw.service.chat.async.AsyncChatResultStore;
import com.springclaw.service.chat.async.ChatMessageProducer;
import com.springclaw.service.event.MessageEventService;
import com.springclaw.web.auth.RequestUserContext;
import com.springclaw.web.auth.RequestUserContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * run 控制端点(spec 2026-11-09-run-cancellation-and-steering §3.5):
 * 登录用户、归属判定所需的 username 与 ADMIN 标记、可选请求体,业务错误原样以业务码返回。
 */
class ChatControllerRunControlTest {

    @AfterEach
    void clearContext() {
        RequestUserContextHolder.clear();
    }

    @Test
    void cancelRunPassesReasonAndCallerIdentity() {
        RunControlService control = mock(RunControlService.class);
        Map<String, Object> outcome = Map.of("runId", "r1", "status", "CANCELLED", "cancelled", true);
        when(control.cancel("r1", "方向跑偏了", "alice", false)).thenReturn(outcome);
        login("alice", "USER");

        ApiResponse<Map<String, Object>> response =
                controller(control).cancelRun("r1", new ChatController.RunCancelRequest("方向跑偏了"));

        assertThat(response.getCode()).isZero();
        assertThat(response.getData()).isEqualTo(outcome);
    }

    @Test
    void cancelRunWithoutBodyAndWithAdminRole() {
        RunControlService control = mock(RunControlService.class);
        Map<String, Object> outcome = Map.of("runId", "r1", "status", "CANCELLED", "cancelled", true);
        when(control.cancel("r1", null, "root", true)).thenReturn(outcome);
        login("root", "ADMIN");

        ApiResponse<Map<String, Object>> response = controller(control).cancelRun("r1", null);

        assertThat(response.getData()).isEqualTo(outcome);
    }

    @Test
    void steerRunPassesMessage() {
        RunControlService control = mock(RunControlService.class);
        Map<String, Object> outcome = Map.of("runId", "r1", "queued", true);
        when(control.steer("r1", "只改 README", "alice", false)).thenReturn(outcome);
        login("alice", "USER");

        ApiResponse<Map<String, Object>> response =
                controller(control).steerRun("r1", new ChatController.RunSteerRequest("只改 README"));

        assertThat(response.getData()).isEqualTo(outcome);
    }

    @Test
    void runControlRequiresLogin() {
        ChatController controller = controller(mock(RunControlService.class));

        assertThatThrownBy(() -> controller.cancelRun("r1", null))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(40101));
        assertThatThrownBy(() -> controller.steerRun("r1", null))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(40101));
    }

    @Test
    void ownershipAndStateErrorsKeepTheirBusinessCodes() {
        RunControlService control = mock(RunControlService.class);
        when(control.cancel("r1", null, "alice", false))
                .thenThrow(new BusinessException(40073, "无权操作该 run"));
        when(control.steer("r1", "x", "alice", false))
                .thenThrow(new BusinessException(40075, "仅 RUNNING 状态的 run 可转向,当前: COMPLETED"));
        login("alice", "USER");
        ChatController controller = controller(control);

        assertThatThrownBy(() -> controller.cancelRun("r1", null))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(40073));
        assertThatThrownBy(() -> controller.steerRun("r1", new ChatController.RunSteerRequest("x")))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(40075));
    }

    private static ChatController controller(RunControlService runControlService) {
        return new ChatController(
                mock(ChatService.class),
                mock(ChatMessageProducer.class),
                mock(AsyncChatResultStore.class),
                mock(MessageEventService.class),
                mock(AiProviderService.class),
                mock(AgentActionProposalService.class),
                mock(AgentRunTraceService.class),
                new DefaultRunIdentityFactory(),
                mock(AuthService.class),
                mock(RunLifecycleBridge.class),
                mock(ConversationHistoryDeriver.class),
                runControlService,
                "canonical"
        );
    }

    private static void login(String username, String roleCode) {
        RequestUserContextHolder.set(
                new RequestUserContext(username, roleCode, System.currentTimeMillis() + 60_000));
    }
}
