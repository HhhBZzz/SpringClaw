package com.springclaw.testsupport;

import redis.clients.jedis.JedisPooled;

/**
 * 测试用的单节点 Redis 客户端。调用方先用 {@link ExternalServiceGuard#refuseDefaultEndpoint} 过一遍端点再连;
 * 换栈时只改这里的实现,调用方不动。
 */
public final class TestRedisClients {

    private TestRedisClients() {
    }

    public static JedisPooled singleton(String host, int port) {
        return new JedisPooled(host, port);
    }
}
