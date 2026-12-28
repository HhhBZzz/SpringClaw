package com.springclaw.testsupport;

import org.springframework.test.context.ContextConfigurationAttributes;
import org.springframework.test.context.ContextCustomizer;
import org.springframework.test.context.ContextCustomizerFactory;

import java.util.List;

public class ExternalServiceGuardCustomizerFactory implements ContextCustomizerFactory {

    // 所有测试类共用一个实例:ContextCustomizer 按相等性进入上下文缓存键,每次新建会让各测试类各启一份上下文。
    private static final ContextCustomizer GUARD = (context, mergedConfig) ->
            context.addBeanFactoryPostProcessor(new ExternalServiceGuard(context.getEnvironment()));

    @Override
    public ContextCustomizer createContextCustomizer(Class<?> testClass,
                                                     List<ContextConfigurationAttributes> configAttributes) {
        return GUARD;
    }
}
