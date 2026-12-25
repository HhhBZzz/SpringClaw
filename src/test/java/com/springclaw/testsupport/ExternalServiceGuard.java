package com.springclaw.testsupport;

import org.redisson.api.RedissonClient;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 测试上下文把 MySQL / Redis / RabbitMQ 指向回环地址的默认端口时,在创建任何 bean 之前拒绝启动。
 * 不经 Spring 上下文、自己建客户端的测试用 {@link #refuseDefaultEndpoint} 过同一条规则。
 */
public final class ExternalServiceGuard implements BeanFactoryPostProcessor {

    private static final Pattern HOST_AND_PORT = Pattern.compile("^(?<host>\\[[^\\]]+]|[^:]+)(?::(?<port>\\d+))?$");

    private static final String ADVICE = "Default ports on the loopback interface belong to real services, not to "
            + "tests. Run the tests through scripts/it.sh, or point MYSQL_PORT, REDIS_PORT, "
            + "SPRINGCLAW_REDISSON_ADDRESS and RABBITMQ_PORT at services you created for testing.";

    private final Environment env;

    ExternalServiceGuard(Environment env) {
        this.env = env;
    }

    /**
     * {@code address} 是测试自己要连的 URL;指向回环地址的默认端口时抛 {@link IllegalStateException}。
     */
    public static void refuseDefaultEndpoint(String address, String service, int defaultPort) {
        List<String> refused = defaultEndpoints(address, service, defaultPort);
        if (!refused.isEmpty()) {
            throw new IllegalStateException("Refusing to connect to " + String.join(", ", refused)
                    + " from a test. " + ADVICE);
        }
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        Set<String> refused = new LinkedHashSet<>();

        if (defines(beanFactory, DataSource.class)) {
            refused.addAll(defaultEndpoints(env.getProperty("spring.datasource.url"), "MySQL", 3306));
        }
        if (defines(beanFactory, RedisConnectionFactory.class)) {
            String url = env.getProperty("spring.data.redis.url");
            if (StringUtils.hasText(url)) {
                refused.addAll(defaultEndpoints(url, "Redis", 6379));
            } else {
                addIfDefault(refused, "Redis", env.getProperty("spring.data.redis.host", "localhost"),
                        env.getProperty("spring.data.redis.port", Integer.class, 6379), 6379);
            }
        }
        if (defines(beanFactory, RedissonClient.class)) {
            refused.addAll(defaultEndpoints(
                    env.getProperty("springclaw.redisson.address", "redis://127.0.0.1:6379"), "Redis", 6379));
        }
        if (defines(beanFactory, ConnectionFactory.class)) {
            String addresses = env.getProperty("spring.rabbitmq.addresses");
            if (StringUtils.hasText(addresses)) {
                refused.addAll(defaultEndpoints(addresses, "RabbitMQ", 5672));
            } else {
                addIfDefault(refused, "RabbitMQ", env.getProperty("spring.rabbitmq.host", "localhost"),
                        env.getProperty("spring.rabbitmq.port", Integer.class, 5672), 5672);
            }
        }

        if (!refused.isEmpty()) {
            throw new IllegalStateException("Refusing to start a test context that would connect to "
                    + String.join(", ", refused) + ". " + ADVICE);
        }
    }

    private static boolean defines(ConfigurableListableBeanFactory beanFactory, Class<?> type) {
        return beanFactory.getBeanNamesForType(type, true, false).length > 0;
    }

    /** {@code location} 是 URL 或逗号分隔的 host[:port] 列表,逐个主机判断;省略的端口按 defaultPort。 */
    private static List<String> defaultEndpoints(String location, String service, int defaultPort) {
        List<String> refused = new ArrayList<>();
        if (!StringUtils.hasText(location)) {
            return refused;
        }
        int schemeEnd = location.indexOf("://");
        String authority = (schemeEnd < 0 ? location : location.substring(schemeEnd + 3)).split("[/?]", 2)[0];
        String hosts = authority.substring(authority.lastIndexOf('@') + 1);
        for (String entry : hosts.split(",")) {
            Matcher hostAndPort = HOST_AND_PORT.matcher(entry.strip());
            if (hostAndPort.matches()) {
                String port = hostAndPort.group("port");
                addIfDefault(refused, service, hostAndPort.group("host"),
                        port == null ? defaultPort : Integer.parseInt(port), defaultPort);
            }
        }
        return refused;
    }

    private static void addIfDefault(Collection<String> refused, String service, String host, int port,
                                     int defaultPort) {
        String name = host.replace("[", "").replace("]", "").toLowerCase(Locale.ROOT);
        boolean loopback = name.equals("localhost") || name.equals("::1") || name.equals("0.0.0.0")
                || name.startsWith("127.");
        if (loopback && port == defaultPort) {
            refused.add(service + " at " + host + ":" + port);
        }
    }
}
