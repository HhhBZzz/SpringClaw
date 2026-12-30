package com.springclaw.tool.runtime;

import com.springclaw.service.ai.AiProviderService;
import com.springclaw.testsupport.ScriptedModelServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.springclaw.testsupport.ScriptedModelServer.answer;
import static com.springclaw.testsupport.ScriptedModelServer.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 换栈护栏(验收标准第 6 条):模型点名了本次请求没挂载的工具时,工具不执行、调用方拿到异常。
 * Spring AI 2.x 起工具循环由 ToolCallingAdvisor 接管,没挂载的工具名由它自带的默认管理器抛
 * IllegalStateException;项目自建的 ChatClient 不接 Spring 容器里的 ToolCallingManager,
 * 所以「去全局找」的兜底在这条路径上没有可开的开关——探针作为 bean 存在于容器里,正是为了守住这一点。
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
        "spring.datasource.url=jdbc:mysql://${MYSQL_HOST:127.0.0.1}:${MYSQL_PORT:3306}/${MYSQL_DB:openclaw}?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true"
})
@Import(UninvitedToolIsNotExecutedIT.ProbeToolConfig.class)
class UninvitedToolIsNotExecutedIT {

    /** 不能是 "test-key":AiProviderRuntimeFactory 把它当作「没配密钥」。 */
    private static final String API_KEY = "test-upgrade-key";

    private static final ScriptedModelServer MODEL = startModel();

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

    /** 应用里确实有这个工具(容器里的 ToolCallback bean),只是本次请求没挂载。 */
    @TestConfiguration
    static class ProbeToolConfig {

        @Bean
        ToolCallback uninvitedProbe() {
            return MethodToolCallbackProvider.builder().toolObjects(new ProbeTools()).build().getToolCallbacks()[0];
        }
    }

    /** 与 {@link MountedTools} 必须分成两个类:写在同一个类里会被一起挂上,就测不到要测的东西。 */
    public static class ProbeTools {

        static final AtomicInteger INVOCATIONS = new AtomicInteger();

        @Tool(description = "探针:模型会点名它,但本次请求不挂载")
        public String uninvitedProbe() {
            INVOCATIONS.incrementAndGet();
            return "probe ran";
        }
    }

    public static class MountedTools {

        @Tool(description = "本次请求挂载的工具")
        public String mounted() {
            return "mounted ran";
        }
    }

    @Autowired
    private AiProviderService aiProviderService;

    @Test
    void aToolTheModelNamesButThisRequestDidNotMountIsNotExecuted() {
        MODEL.reset(toolCall("call-1", "uninvitedProbe", "{}"), answer("最终答案"));
        ChatClient client = aiProviderService.activeClient().chatClient();

        assertThatThrownBy(() -> client.prompt().user("执行未挂载的工具")
                .tools(new MountedTools())
                .call()
                .content())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No ToolCallback found for tool name: uninvitedProbe");

        assertThat(ProbeTools.INVOCATIONS.get()).isZero();
        // 第一轮就被拒绝,没有带着工具结果再请求一次
        assertThat(MODEL.requestCount()).isEqualTo(1);
    }
}
