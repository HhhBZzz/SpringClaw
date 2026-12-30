package com.springclaw.testsupport;

import redis.clients.jedis.RedisClient;

/**
 * 测试用的单节点 Redis 客户端。守卫在方法里强制:端点指向回环地址的默认端口(127.0.0.1:6379)会被拒绝,
 * 本机 6379 上可能是别的项目正在用的服务;测试连的 Redis 一律来自 scripts/it.sh 或环境指定的端口。
 */
public final class TestRedisClients {

    private TestRedisClients() {
    }

    public static RedisClient singleton(String host, int port) {
        ExternalServiceGuard.refuseDefaultEndpoint("redis://" + host + ":" + port, "Redis", 6379);
        return RedisClient.builder().hostAndPort(host, port).build();
    }
}