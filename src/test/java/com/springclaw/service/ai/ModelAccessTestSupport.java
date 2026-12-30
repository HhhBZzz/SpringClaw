package com.springclaw.service.ai;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.springclaw.config.ai.SpringClawAiProperties;
import com.springclaw.service.chat.impl.ChatResponsePolicyService;
import com.springclaw.service.chat.impl.ModelCallExecutor;
import com.springclaw.service.chat.impl.ModelTransportGuardService;
import com.springclaw.service.usage.LlmUsageRecordService;
import com.springclaw.testsupport.ScriptedModelServer;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 模型接入层护栏测试的公共夹具:两个假模型供应商 + 指向它们的 {@link AiProviderService},
 * 不起 Spring 上下文、不读环境变量里的密钥。
 */
final class ModelAccessTestSupport {

    static final String API_KEY = "test-upgrade-key";   // 不能是 "test-key":工厂把它当作「没配密钥」
    static final String MODEL_A = "m-a";
    static final String MODEL_B = "m-b";

    private static final String DEFAULT_ANSWER = "默认回答";
    private static final long PROBE_TIMEOUT_SECONDS = 30;

    /** Spring AI 的 {@code MessageAggregator} 日志器:流式读超时时它在框架内部按 ERROR 打堆栈。 */
    private static final String MESSAGE_AGGREGATOR_LOGGER = "org.springframework.ai.chat.model.MessageAggregator";

    private ModelAccessTestSupport() {
    }

    /** 两个互不相干的假模型服务器;a 是 primary(模型 {@link #MODEL_A}),b 是 qwen(模型 {@link #MODEL_B})。 */
    record TwoProviders(ScriptedModelServer a, ScriptedModelServer b) implements AutoCloseable {
        @Override
        public void close() {
            try {
                a.close();
            } finally {
                b.close();
            }
        }
    }

    /** 订阅一条流后的结局:收到的片、终止性错误、是否正常完成。 */
    record Probe<T>(List<T> items, Throwable error, boolean completed) {
    }

    static TwoProviders servers() throws IOException {
        return new TwoProviders(
                ScriptedModelServer.start(ScriptedModelServer.answer(DEFAULT_ANSWER)),
                ScriptedModelServer.start(ScriptedModelServer.answer(DEFAULT_ANSWER))
        );
    }

    /** primary 指向 a、qwen 指向 b,其余三个禁用;primary 只给一个模型,失败后才会切到 qwen。 */
    static SpringClawAiProperties properties(String aBaseUrl, String bBaseUrl, int timeoutSeconds) {
        SpringClawAiProperties properties = new SpringClawAiProperties();
        SpringClawAiProperties.Provider primary = properties.getProviders().getPrimary();
        primary.setApiKey(API_KEY);
        primary.setBaseUrl(aBaseUrl);
        primary.setModel(MODEL_A);
        primary.setModels(List.of(MODEL_A));
        SpringClawAiProperties.Provider qwen = properties.getProviders().getQwen();
        qwen.setApiKey(API_KEY);
        qwen.setBaseUrl(bBaseUrl);
        qwen.setModel(MODEL_B);
        qwen.setModels(List.of(MODEL_B));
        properties.getProviders().getCodingPlan().setEnabled(false);
        properties.getProviders().getDeepSeek().setEnabled(false);
        properties.getProviders().getVolcengineCodingPlan().setEnabled(false);
        properties.setActiveProvider("primary");
        properties.setRequestTimeoutSeconds(timeoutSeconds);
        return properties;
    }

    /**
     * 与 AiProviderServiceTest.newService 同一写法,只有工具管理器不同:旧栈(Spring AI 1.1.2)的 ChatClient 不自动注册
     * ToolCallAdvisor,工具循环在 OpenAiChatModel 内部、用的是传给它的管理器,所以这里必须是能真正执行工具的
     * {@link ToolCallingManager#builder()}(生产环境由 ToolCallingAutoConfiguration 提供同款),mock 会在工具循环里 NPE。
     * 环境变量一律读成空串,不碰机器上的真实密钥。
     */
    static AiProviderService service(SpringClawAiProperties properties) {
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("restClientBuilder", RestClient.builder());
        beanFactory.addBean("webClientBuilder", WebClient.builder());
        ObjectProvider<RestClient.Builder> restProvider = beanFactory.getBeanProvider(RestClient.Builder.class);
        ObjectProvider<WebClient.Builder> webProvider = beanFactory.getBeanProvider(WebClient.Builder.class);
        RetryTemplate retryTemplate = RetryTemplate.builder().maxAttempts(1).build();
        AiProviderStateService stateService = mock(AiProviderStateService.class);
        when(stateService.resolvePreferredProvider("primary")).thenReturn("primary");
        when(stateService.resolvePreferredModel(anyString(), anyString())).thenAnswer(invocation -> invocation.getArgument(1));
        when(stateService.switchMode()).thenReturn("runtime-memory");

        return new AiProviderService(
                properties,
                stateService,
                ToolCallingManager.builder().build(),
                retryTemplate,
                ObservationRegistry.NOOP,
                restProvider,
                webProvider,
                key -> ""
        );
    }

    static ModelTransportGuardService guard() {
        return new ModelTransportGuardService(new ChatResponsePolicyService(""), 90, 2);
    }

    static ModelCallExecutor executor(AiProviderService service, ModelTransportGuardService guard) {
        return new ModelCallExecutor(service, guard, mock(LlmUsageRecordService.class), 2, 0);
    }

    static String call(AiProviderService service) {
        return service.activeClient().chatClient().prompt().system("你是助手").user("你好").call().content();
    }

    static Flux<String> stream(AiProviderService service) {
        return service.activeClient().chatClient().prompt().system("你是助手").user("你好").stream().content();
    }

    /** 订阅并等到流终止(完成或出错);{@link #PROBE_TIMEOUT_SECONDS} 秒内不结束就当作测试失败抛出。 */
    static <T> Probe<T> probe(Flux<T> flux) throws InterruptedException {
        List<T> items = new ArrayList<>();
        CountDownLatch terminated = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        AtomicBoolean completed = new AtomicBoolean(false);
        flux.subscribe(items::add,
                failure -> {
                    error.set(failure);
                    terminated.countDown();
                },
                () -> {
                    completed.set(true);
                    terminated.countDown();
                });
        if (!terminated.await(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw new IllegalStateException("流在 " + PROBE_TIMEOUT_SECONDS + " 秒内没有结束");
        }
        return new Probe<>(List.copyOf(items), error.get(), completed.get());
    }

    /**
     * 在 {@code action} 执行期间把 {@link #MESSAGE_AGGREGATOR_LOGGER} 调到 OFF,结束后(含抛错)恢复原级别。
     * 故意制造读超时的用例必然让它在框架内部打 3 段堆栈,那不是被测行为;只在这几处临时压掉,不新建全局日志配置。
     * 日志实现不是 Logback 时照常执行,只是压不住噪音。
     */
    static <T> T withoutMessageAggregatorLogs(Callable<T> action) throws Exception {
        if (!(LoggerFactory.getLogger(MESSAGE_AGGREGATOR_LOGGER) instanceof Logger logger)) {
            return action.call();
        }
        Level previous = logger.getLevel();
        logger.setLevel(Level.OFF);
        try {
            return action.call();
        } finally {
            logger.setLevel(previous);
        }
    }

    static ChatClient withAdvisor(ChatClient chatClient, Advisor advisor) {
        return chatClient.mutate().defaultAdvisors(advisor).build();
    }

    static class EchoTool {

        @Tool(description = "回显文本")
        public String echo(String text) {
            return text;
        }
    }
}
