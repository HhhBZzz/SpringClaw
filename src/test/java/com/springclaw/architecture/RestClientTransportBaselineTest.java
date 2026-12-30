package com.springclaw.architecture;

import com.springclaw.testsupport.UpgradeBaseline;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 换栈护栏:默认 RestClient({@code RestClient.builder().build()})落在哪个 HTTP 库上。
 * 底层实现按类路径探测,是隐式的;它能被观察到的痕迹是发出的 User-Agent,所以用本地 HttpServer 把收到的头原样回显。
 * 基线只记 "/" 前的库名——版本号升级后会变,不是要守的东西。
 */
class RestClientTransportBaselineTest {

    private HttpServer server;

    @BeforeEach
    void startEchoServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] userAgent = exchange.getRequestHeaders()
                    .getFirst(HttpHeaders.USER_AGENT)
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_PLAIN_VALUE);
            exchange.sendResponseHeaders(200, userAgent.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(userAgent);
            }
        });
        server.start();
    }

    @AfterEach
    void stopEchoServer() {
        server.stop(0);
    }

    @Test
    void defaultRestClientKeepsItsHttpLibrary() {
        String userAgent = RestClient.builder().build()
                .get()
                .uri("http://127.0.0.1:" + server.getAddress().getPort() + "/")
                .retrieve()
                .body(String.class);

        assertThat(userAgent).startsWith("ReactorNetty/");
        UpgradeBaseline.assertEqualsToBaseline("rest-client-user-agent",
                userAgent.substring(0, userAgent.indexOf('/')));
    }
}
