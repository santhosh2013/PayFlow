package com.payflow.gateway;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import static org.assertj.core.api.Assertions.*;

/** Docker-required Redis Lua concurrency and outage tests against a real HTTP downstream. */
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GatewayMessagingIT {
    @Container static final GenericContainer<?> REDIS =
        new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379);
    static final String CLIENT = "198.51.100.23";
    LettuceConnectionFactory connections;
    StringRedisTemplate redis;
    GatewayController controller;
    HttpServer downstream;
    final AtomicInteger forwarded = new AtomicInteger();

    @BeforeEach void setup() throws Exception {
        var client = LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(1))
            .shutdownTimeout(Duration.ZERO).build();
        connections = new LettuceConnectionFactory(
            new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)), client);
        connections.afterPropertiesSet();
        redis = new StringRedisTemplate(connections);
        redis.afterPropertiesSet();
        downstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        downstream.createContext("/api/auth/login", exchange -> {
            forwarded.incrementAndGet();
            exchange.getRequestBody().close();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        downstream.start();
        controller = new GatewayController(redis, new MockEnvironment().withProperty("AUTH_SERVICE_URL",
            "http://127.0.0.1:" + downstream.getAddress().getPort()));
    }
    @AfterEach void cleanup() {
        if (downstream != null) downstream.stop(0);
        if (connections != null) connections.destroy();
    }
    MockHttpServletRequest request() {
        var request = new MockHttpServletRequest("POST", "/api/auth/login");
        request.setRemoteAddr(CLIENT);
        return request;
    }
    @Test @Order(1)
    void concurrentRequestsRespectAtomicThirtyRequestWindowAndExpiry() throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(12)) {
            var responses = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 40; i++) responses.add(pool.submit(() -> {
                start.await();
                var response = controller.proxy(request(), null);
                if (response.getStatusCode().value() == 429) {
                    assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("60");
                }
                return response.getStatusCode().value();
            }));
            start.countDown();
            int accepted = 0, rejected = 0;
            for (var response : responses) {
                int status = response.get(30, TimeUnit.SECONDS);
                if (status == 204) accepted++;
                else { assertThat(status).isEqualTo(429); rejected++; }
            }
            assertThat(accepted).isEqualTo(30);
            assertThat(rejected).isEqualTo(10);
        }
        assertThat(forwarded.get()).isEqualTo(30);
        String key = "payflow:rate:auth:" + CLIENT;
        assertThat(redis.opsForValue().get(key)).isEqualTo("40");
        assertThat(redis.getExpire(key, TimeUnit.SECONDS)).isBetween(1L, 60L);
    }
    @Test @Order(2)
    void unavailableRedisFailsClosedWithoutCallingDownstream() {
        redis.opsForValue().set("messaging-test-connectivity", "ready");
        REDIS.stop();
        assertThatThrownBy(() -> controller.proxy(request(), null)).isInstanceOf(DataAccessException.class);
        assertThat(forwarded.get()).isZero();
    }
}
