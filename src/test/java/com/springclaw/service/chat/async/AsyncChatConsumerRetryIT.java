package com.springclaw.service.chat.async;

import com.springclaw.service.auth.AuthService;
import com.springclaw.service.chat.AcceptedChatCommand;
import com.springclaw.service.chat.impl.ChatServiceImpl;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 换栈护栏:固定「一条总是失败的消息共被处理 3 次,然后进死信队列」。
 * 旧栈是 application.yml 的 spring.rabbitmq.listener.simple.retry.max-attempts: 3;
 * 新栈按 D9、R11 写成 max-retries: 2,总次数相同。升级后原样再跑一遍比对。
 * 生产者、消费者、RunIdentityFactory、队列声明、消息转换器与重试配置都是项目自己的;消息链路上只有 ChatService 与结果存储是替身(鉴权 AuthService 照冒烟测试打桩)。
 */
@SpringBootTest(properties = {
        // 以下 10 项照抄 ChatControllerSpringBootCanonicalSmokeIT
        "OPENCLAW_PRIMARY_API_KEY=test-key",
        "spring.ai.model.chat=none",
        "spring.ai.model.embedding=none",
        "springclaw.context.snapshot.factory-enabled=true",
        "springclaw.memory.frame.enabled=true",
        "springclaw.memory.core.enabled=true",
        "springclaw.memory.core.short-term-shadow-enabled=true",
        "springclaw.redisson.enabled=true",
        "springclaw.memory.vector-enabled=false",
        "spring.datasource.url=jdbc:mysql://${MYSQL_HOST:127.0.0.1}:${MYSQL_PORT:3306}/${MYSQL_DB:openclaw}?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true",
        // 本测试专用的交换机与队列:同一轮 Failsafe 里前面集成测试类的上下文还活着,
        // 它们的监听器也订阅着 chat.request.queue,会把这个测试发的消息抢走;
        // 换了名字,只有本测试上下文的监听器收这条队列。
        "springclaw.rabbitmq.chat-exchange=chat.upgrade-retry.exchange",
        "springclaw.rabbitmq.chat-request-queue=chat.upgrade-retry.request",
        "springclaw.rabbitmq.chat-response-queue=chat.upgrade-retry.response",
        "springclaw.rabbitmq.chat-dead-letter-queue=chat.upgrade-retry.dead"
})
@AutoConfigureMockMvc
class AsyncChatConsumerRetryIT {

    private static final String TOKEN = "upgrade-retry-token";
    private static final String USER_ID = "upgrade-retry-user";
    private static final String REQUEST_QUEUE = "chat.upgrade-retry.request";
    private static final String DEAD_LETTER_QUEUE = "chat.upgrade-retry.dead";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AmqpAdmin amqpAdmin;

    /** 声明成具体类:TaskExecutionService 按具体类型 ChatServiceImpl 注入,只实现接口的替身会让上下文起不来。 */
    @MockitoBean
    private ChatServiceImpl chatService;

    @MockitoSpyBean
    private AsyncChatResultStore store;

    @MockitoBean
    private AuthService authService;

    @BeforeEach
    void setUp() {
        when(authService.authenticateToken(TOKEN))
                .thenReturn(new AuthService.UserIdentity(
                        USER_ID,
                        "USER",
                        System.currentTimeMillis() + 60_000
                ));
        when(authService.resolveRoleByUserId(USER_ID)).thenReturn("USER");
    }

    @Test
    void aMessageThatAlwaysFailsIsProcessedThreeTimesThenDeadLettered() throws Exception {
        when(chatService.chat(any(AcceptedChatCommand.class))).thenThrow(new IllegalStateException("boom"));
        // markFailed 在 consume 的 catch 里、但不在内层 try 里:它抛出的异常会传出 consume,监听器才会重试
        doThrow(new IllegalStateException("store down")).when(store).markFailed(any(), anyString());

        mockMvc.perform(post("/api/chat/async")
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sessionKey": "s-1", "message": "hi", "channel": "api", "responseMode": "agent"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        // 带 timeout 的两条:数到 3 次即通过,守「至少 3 次」;偏多由末尾两条不带 timeout 的守住
        verify(chatService, timeout(20_000).times(3)).chat(any(AcceptedChatCommand.class));
        // 第二条也要 timeout:第 3 次 chat 一登记,不带 timeout 的下一条会抢在第 3 次 markFailed 之前
        verify(store, timeout(20_000).times(3)).markFailed(any(), anyString());

        // 重试用尽后 default-requeue-rejected: false,消息经 x-dead-letter-exchange 进死信队列
        Awaitility.await().atMost(20, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(amqpAdmin.getQueueInfo(DEAD_LETTER_QUEUE).getMessageCount()).isEqualTo(1));
        assertThat(amqpAdmin.getQueueInfo(REQUEST_QUEUE).getMessageCount()).isZero();

        // 最后两条不带 timeout:消息进了死信队列就不会再被处理,这里核到的是最终次数,偏多、偏少都失败
        verify(chatService, times(3)).chat(any(AcceptedChatCommand.class));
        verify(store, times(3)).markFailed(any(), anyString());
    }
}
