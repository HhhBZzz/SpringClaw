package com.springclaw.testsupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.api.RedissonClient;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.TestContextManager;

import javax.sql.DataSource;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class ExternalServiceGuardTest {

    private final Map<String, Object> properties = new HashMap<>();
    private final GenericApplicationContext context = new GenericApplicationContext();

    @BeforeEach
    void wireProperties() {
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));
    }

    @AfterEach
    void closeContext() {
        context.close();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "jdbc:mysql://127.0.0.1:3306/springclaw?useSSL=false  | MySQL at 127.0.0.1:3306",
            "jdbc:mysql://127.0.0.1:3306?useSSL=false             | MySQL at 127.0.0.1:3306",
            "jdbc:mysql://127.0.0.2:3306/springclaw               | MySQL at 127.0.0.2:3306",
            "jdbc:mysql://localhost/springclaw                   | MySQL at localhost:3306",
            "jdbc:mysql://127.0.0.1/springclaw                    | MySQL at 127.0.0.1:3306",
            "jdbc:mysql://[::1]:3306/springclaw                   | MySQL at [::1]:3306",
            "jdbc:mysql://0.0.0.0:3306/springclaw                 | MySQL at 0.0.0.0:3306",
            "jdbc:mysql://LOCALHOST:3306/springclaw               | MySQL at LOCALHOST:3306",
            "jdbc:mysql://db.example.com:3306,127.0.0.1:3306/db | MySQL at 127.0.0.1:3306",
    })
    void refusesMySqlOnADefaultLoopbackEndpoint(String url, String expected) {
        context.registerBean(DataSource.class, () -> mock(DataSource.class));
        properties.put("spring.datasource.url", url);

        assertRefused(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "jdbc:mysql://127.0.0.1:3307/springclaw",
            "jdbc:mysql://db.example.com:3306/springclaw",
            "jdbc:mysql://db.example.com:3306,127.0.0.1:3307/db",
    })
    void allowsMySqlAwayFromDefaultLoopbackEndpoints(String url) {
        context.registerBean(DataSource.class, () -> mock(DataSource.class));
        properties.put("spring.datasource.url", url);

        guard();
    }

    @ParameterizedTest
    @CsvSource({"127.0.0.1,6379", "localhost,6379", "::1,6379"})
    void refusesRedisOnADefaultLoopbackEndpoint(String host, int port) {
        context.registerBean(RedisConnectionFactory.class, () -> mock(RedisConnectionFactory.class));
        properties.put("spring.data.redis.host", host);
        properties.put("spring.data.redis.port", port);

        assertRefused("Redis at " + host + ":6379");
    }

    @Test
    void refusesRedisWhenHostAndPortAreLeftAtTheFrameworkDefaults() {
        context.registerBean(RedisConnectionFactory.class, () -> mock(RedisConnectionFactory.class));

        assertRefused("Redis at localhost:6379");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "redis://127.0.0.1:6379           | Redis at 127.0.0.1:6379",
            "rediss://127.0.0.1               | Redis at 127.0.0.1:6379",
            "redis://:dummy-password@localhost:6379/0 | Redis at localhost:6379",
            "redis://[::1]:6379               | Redis at [::1]:6379",
    })
    void refusesRedisUrlsOnADefaultLoopbackEndpoint(String url, String expected) {
        context.registerBean(RedisConnectionFactory.class, () -> mock(RedisConnectionFactory.class));
        properties.put("spring.data.redis.url", url);

        assertRefused(expected);
    }

    @Test
    void takesTheRedisUrlOverHostAndPortWhenBothAreSet() {
        context.registerBean(RedisConnectionFactory.class, () -> mock(RedisConnectionFactory.class));
        properties.put("spring.data.redis.host", "127.0.0.1");
        properties.put("spring.data.redis.port", "6379");
        properties.put("spring.data.redis.url", "redis://127.0.0.1:6380");

        guard();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1:6379", "localhost:6379"})
    void refusesRedissonOnADefaultLoopbackEndpoint(String address) {
        context.registerBean(RedissonClient.class, () -> mock(RedissonClient.class));
        properties.put("springclaw.redisson.address", "redis://" + address);

        assertRefused("Redis at " + address);
    }

    @Test
    void refusesRedissonWhenNoAddressIsConfigured() {
        context.registerBean(RedissonClient.class, () -> mock(RedissonClient.class));

        assertRefused("Redis at 127.0.0.1:6379");
    }

    @Test
    void allowsRedissonOnAnotherPort() {
        context.registerBean(RedissonClient.class, () -> mock(RedissonClient.class));
        properties.put("springclaw.redisson.address", "redis://127.0.0.1:6380");

        guard();
    }

    @ParameterizedTest
    @CsvSource({"127.0.0.1,5672", "localhost,5672"})
    void refusesRabbitMqOnADefaultLoopbackEndpoint(String host, int port) {
        context.registerBean(ConnectionFactory.class, () -> mock(ConnectionFactory.class));
        properties.put("spring.rabbitmq.host", host);
        properties.put("spring.rabbitmq.port", port);

        assertRefused("RabbitMQ at " + host + ":5672");
    }

    @Test
    void refusesRabbitMqWhenHostAndPortAreLeftAtTheFrameworkDefaults() {
        context.registerBean(ConnectionFactory.class, () -> mock(ConnectionFactory.class));

        assertRefused("RabbitMQ at localhost:5672");
    }

    @Test
    void refusesRabbitMqAddressesEvenWhenHostAndPortPointSomewhereElse() {
        context.registerBean(ConnectionFactory.class, () -> mock(ConnectionFactory.class));
        properties.put("spring.rabbitmq.host", "10.0.0.9");
        properties.put("spring.rabbitmq.port", "5673");
        properties.put("spring.rabbitmq.addresses", "10.0.0.9:5673,127.0.0.1:5672");

        assertRefused("RabbitMQ at 127.0.0.1:5672");
    }

    @Test
    void allowsRabbitMqOnAnotherPort() {
        context.registerBean(ConnectionFactory.class, () -> mock(ConnectionFactory.class));
        properties.put("spring.rabbitmq.host", "127.0.0.1");
        properties.put("spring.rabbitmq.port", "55672");

        guard();
    }

    @Test
    void checksOnlyTheClientsTheContextActuallyDefines() {
        properties.put("spring.datasource.url", "jdbc:mysql://127.0.0.1:3306/openclaw");
        context.registerBean(RedisConnectionFactory.class, () -> mock(RedisConnectionFactory.class));
        properties.put("spring.data.redis.host", "127.0.0.1");
        properties.put("spring.data.redis.port", "6380");

        guard();
    }

    @Test
    void listsEveryRefusedEndpoint() {
        context.registerBean(DataSource.class, () -> mock(DataSource.class));
        context.registerBean(RedisConnectionFactory.class, () -> mock(RedisConnectionFactory.class));
        context.registerBean(RedissonClient.class, () -> mock(RedissonClient.class));
        context.registerBean(ConnectionFactory.class, () -> mock(ConnectionFactory.class));
        properties.put("spring.datasource.url", "jdbc:mysql://127.0.0.1:3306/openclaw");

        assertRefused("MySQL at 127.0.0.1:3306",
                "Redis at localhost:6379",
                "RabbitMQ at localhost:5672");
    }

    @Test
    void stopsTheContextBeforeAnyBeanIsCreated() {
        AtomicBoolean beanCreated = new AtomicBoolean();
        context.registerBean(DataSource.class, () -> {
            beanCreated.set(true);
            return mock(DataSource.class);
        });
        properties.put("spring.datasource.url", "jdbc:mysql://127.0.0.1:3306/openclaw");
        context.addBeanFactoryPostProcessor(new ExternalServiceGuard(context.getEnvironment()));

        assertThatThrownBy(context::refresh)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("scripts/it.sh");
        assertThat(beanCreated).isFalse();
    }

    @Test
    void letsTheContextStartOnceThePortIsNotTheDefaultOne() {
        AtomicBoolean beanCreated = new AtomicBoolean();
        context.registerBean(DataSource.class, () -> {
            beanCreated.set(true);
            return mock(DataSource.class);
        });
        properties.put("spring.datasource.url", "jdbc:mysql://127.0.0.1:13306/openclaw");
        context.addBeanFactoryPostProcessor(new ExternalServiceGuard(context.getEnvironment()));

        context.refresh();

        assertThat(beanCreated).isTrue();
    }

    @Test
    void guardsSpringBootTestContextsWithoutBeingListedOnThem() {
        assertThatThrownBy(() -> new TestContextManager(DefaultEndpointProbe.class)
                .prepareTestInstance(new DefaultEndpointProbe()))
                .rootCause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MySQL at 127.0.0.1:3306")
                .hasMessageContaining("scripts/it.sh");
    }

    @Test
    void letsSpringBootTestContextsStartWhenTheEndpointIsExplicit() throws Exception {
        ExplicitEndpointProbe probe = new ExplicitEndpointProbe();

        new TestContextManager(ExplicitEndpointProbe.class).prepareTestInstance(probe);

        assertThat(probe.dataSource).isNotNull();
    }

    @Test
    void identicallyConfiguredTestClassesStillShareOneContext() throws Exception {
        TestContextManager first = new TestContextManager(ExplicitEndpointProbe.class);
        TestContextManager twin = new TestContextManager(ExplicitEndpointProbeTwin.class);
        first.prepareTestInstance(new ExplicitEndpointProbe());
        twin.prepareTestInstance(new ExplicitEndpointProbeTwin());

        assertThat(twin.getTestContext().getApplicationContext())
                .isSameAs(first.getTestContext().getApplicationContext());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "redis://127.0.0.1:6379  | Redis at 127.0.0.1:6379",
            "redis://127.0.0.1       | Redis at 127.0.0.1:6379",
            "redis://localhost:6379 | Redis at localhost:6379",
    })
    void refusesDefaultLoopbackEndpointsForClientsBuiltOutsideASpringContext(String address, String expected) {
        assertThatThrownBy(() -> ExternalServiceGuard.refuseDefaultEndpoint(address, "Redis", 6379))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(expected)
                .hasMessageContaining("scripts/it.sh");
    }

    @ParameterizedTest
    @ValueSource(strings = {"redis://127.0.0.1:16379", "redis://db.example.com:6379"})
    void letsClientsBuiltOutsideASpringContextUseOtherEndpoints(String address) {
        ExternalServiceGuard.refuseDefaultEndpoint(address, "Redis", 6379);
    }

    private void guard() {
        // 只带上本用例设置的属性,避免运行环境里的同名变量(例如 scripts/it.sh 导出的)参与判断。
        MockEnvironment configured = new MockEnvironment();
        properties.forEach(configured::withProperty);
        new ExternalServiceGuard(configured).postProcessBeanFactory(context.getBeanFactory());
    }

    private void assertRefused(String... endpoints) {
        assertThatThrownBy(this::guard)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContainingAll(endpoints)
                .hasMessageContaining("scripts/it.sh");
    }

    @SpringBootTest(classes = ProbeConfig.class, properties = "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/probe")
    static class DefaultEndpointProbe {

        @Autowired
        DataSource dataSource;
    }

    @SpringBootTest(classes = ProbeConfig.class, properties = "spring.datasource.url=jdbc:mysql://127.0.0.1:13306/probe")
    static class ExplicitEndpointProbe {

        @Autowired
        DataSource dataSource;
    }

    @SpringBootTest(classes = ProbeConfig.class, properties = "spring.datasource.url=jdbc:mysql://127.0.0.1:13306/probe")
    static class ExplicitEndpointProbeTwin {

        @Autowired
        DataSource dataSource;
    }

    @Configuration(proxyBeanMethods = false)
    static class ProbeConfig {

        @Bean
        DataSource dataSource() {
            return mock(DataSource.class);
        }
    }
}
