package com.payflow.gateway;

import com.payflow.common.ApiException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real HTTP forwarding with the Redis boundary mocked to isolate gateway policy. */
class GatewayControllerTest {
    StringRedisTemplate redis;
    MockEnvironment environment;
    GatewayController controller;
    @BeforeEach void setup() {
        redis = mock(StringRedisTemplate.class); environment = new MockEnvironment();
        when(redis.execute(any(RedisScript.class), anyList())).thenReturn(1L);
        controller = new GatewayController(redis, environment);
    }
    @Test void allowlistRejectsInternalPathsAndPrefixLookalikes() {
        for (String path : new String[] {"/internal/accounts", "/api/accounts-evil", "/api/auth/unknown", "/api/admin/users"}) {
            assertThatThrownBy(() -> controller.route(path)).isInstanceOfSatisfying(ApiException.class,
                ex -> assertThat(ex.status().value()).isEqualTo(404));
        }
        assertThat(controller.route("/api/accounts")).isEqualTo("http://localhost:8082");
        assertThat(controller.route("/api/accounts/123")).isEqualTo("http://localhost:8082");
    }
    @Test void authRateLimitReturnsRetryAfterWithoutForwarding() throws Exception {
        when(redis.execute(any(RedisScript.class), anyList())).thenReturn(31L);
        var request = new MockHttpServletRequest("POST", "/api/auth/login"); request.setRemoteAddr("127.0.0.1");
        var response = controller.proxy(request, null);
        assertThat(response.getStatusCode().value()).isEqualTo(429);
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("60");
    }
    @Test void unavailableRateLimiterAndOversizedBodyFailClosed() {
        when(redis.execute(any(RedisScript.class), anyList())).thenReturn(null);
        assertThatThrownBy(() -> controller.proxy(new MockHttpServletRequest("POST", "/api/accounts"), null))
            .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.status().value()).isEqualTo(503));
        when(redis.execute(any(RedisScript.class), anyList())).thenReturn(1L);
        var request = new MockHttpServletRequest("POST", "/api/accounts"); request.setContent(new byte[65537]);
        assertThatThrownBy(() -> controller.proxy(request, null)).isInstanceOfSatisfying(ApiException.class,
            ex -> assertThat(ex.status().value()).isEqualTo(413));
    }
    @Test void proxyPreservesAllowedHeadersAndNeverForwardsInternalCredentialsOrCookies() throws Exception {
        var internal = new AtomicReference<String>(); var authorization = new AtomicReference<String>();
        var cookie = new AtomicReference<String>(); var query = new AtomicReference<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/accounts", exchange -> {
            internal.set(exchange.getRequestHeaders().getFirst("X-Internal-Key"));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            cookie.set(exchange.getRequestHeaders().getFirst("Cookie")); query.set(exchange.getRequestURI().getQuery());
            byte[] body = "{\"items\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start();
        try {
            environment.setProperty("ACCOUNT_SERVICE_URL", "http://127.0.0.1:" + server.getAddress().getPort());
            var request = new MockHttpServletRequest("GET", "/api/accounts"); request.setQueryString("page=2");
            request.addHeader("Authorization", "Bearer test-token");
            request.addHeader("X-Internal-Key", "untrusted-client-value"); request.addHeader("Cookie", "session=untrusted");
            var response = controller.proxy(request, null);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            assertThat(response.getBody()).asString(StandardCharsets.UTF_8).isEqualTo("{\"items\":[]}");
            assertThat(authorization.get()).isEqualTo("Bearer test-token"); assertThat(query.get()).isEqualTo("page=2");
            assertThat(internal.get()).isNull(); assertThat(cookie.get()).isNull();
        } finally { server.stop(0); }
    }
}
