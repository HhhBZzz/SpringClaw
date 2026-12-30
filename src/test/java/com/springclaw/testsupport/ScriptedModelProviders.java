package com.springclaw.testsupport;

import org.springframework.test.context.DynamicPropertyRegistry;

import java.io.IOException;
import java.util.List;

/**
 * 全上下文集成测试共用的假模型接入:启动一个 {@link ScriptedModelServer},并把 primary、qwen、coding-plan、deepseek、
 * volcengine-coding-plan 五个供应商的 base-url 与 api-key 都指到它,这样每一轮打到模型的请求都落在同一个脚本上。
 * api-key 不能是 "test-key":AiProviderRuntimeFactory 把它当作「没配密钥」。
 */
public final class ScriptedModelProviders {

    public static final String API_KEY = "test-upgrade-key";

    private static final List<String> PROVIDERS =
            List.of("primary", "qwen", "coding-plan", "deepseek", "volcengine-coding-plan");

    private ScriptedModelProviders() {
    }

    public static ScriptedModelServer startModel() {
        try {
            return ScriptedModelServer.start();
        } catch (IOException ex) {
            throw new IllegalStateException("cannot start scripted model", ex);
        }
    }

    public static void register(DynamicPropertyRegistry registry, ScriptedModelServer model) {
        for (String provider : PROVIDERS) {
            registry.add("springclaw.ai.providers." + provider + ".base-url", model::baseUrl);
            registry.add("springclaw.ai.providers." + provider + ".api-key", () -> API_KEY);
        }
    }
}
