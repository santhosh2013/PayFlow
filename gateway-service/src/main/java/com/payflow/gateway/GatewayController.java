package com.payflow.gateway;

import com.payflow.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.ResourceAccessException;

/** Explicit route allowlist; user-controlled internal credentials never cross the proxy. */
@RestController
public class GatewayController {
    private static final int MAX_BODY = 65536;
    private static final List<String> REQUEST_HEADERS = List.of("Authorization", "Content-Type", "Accept", "Idempotency-Key");
    private static final DefaultRedisScript<Long> RATE_SCRIPT = new DefaultRedisScript<>("""
        local count=redis.call('INCR',KEYS[1])
        if count==1 then redis.call('EXPIRE',KEYS[1],60) end
        return count
        """, Long.class);
    private final StringRedisTemplate redis;
    private final Environment environment;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    public GatewayController(StringRedisTemplate redis, Environment environment) {
        this.redis = redis; this.environment = environment;
    }
    @RequestMapping(value = "/api/**", method = {RequestMethod.GET, RequestMethod.POST})
    public ResponseEntity<byte[]> proxy(HttpServletRequest request, @AuthenticationPrincipal Jwt jwt) throws IOException {
        String path = request.getRequestURI();
        if (!path.matches("/api/[A-Za-z0-9/_-]+")) throw new ApiException(HttpStatus.BAD_REQUEST, "Invalid API path");
        String route = route(path);
        boolean auth = path.startsWith("/api/auth/");
        String identity = auth || jwt == null ? request.getRemoteAddr() : jwt.getSubject();
        long limit = auth ? 30 : 300;
        Long count = redis.execute(RATE_SCRIPT, List.of("payflow:rate:" + (auth ? "auth:" : "api:") + identity));
        if (count == null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Rate limiter unavailable");
        if (count > limit) return ResponseEntity.status(429).header("Retry-After", "60")
            .contentType(MediaType.APPLICATION_PROBLEM_JSON)
            .body("{\"status\":429,\"title\":\"Too Many Requests\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "Request body too large");
        String query = request.getQueryString();
        URI uri = URI.create(route + path + (query == null ? "" : "?" + query));
        var outgoing = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20))
            .method(request.getMethod(), body.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        for (String header : REQUEST_HEADERS) {
            String value = request.getHeader(header);
            if (value != null) outgoing.header(header, value);
        }
        String correlation = org.slf4j.MDC.get("correlationId");
        if (correlation != null) outgoing.header("X-Correlation-ID", correlation);
        try {
            var response = http.send(outgoing.build(), HttpResponse.BodyHandlers.ofByteArray());
            var headers = new HttpHeaders();
            for (String name : List.of("Content-Type", "X-Correlation-ID", "Retry-After", "Location")) {
                response.headers().firstValue(name).ifPresent(value -> headers.set(name, value));
            }
            return new ResponseEntity<>(response.body(), headers, HttpStatusCode.valueOf(response.statusCode()));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Gateway request interrupted");
        } catch (IOException ex) { throw new ResourceAccessException("Downstream connection unavailable", ex); }
    }
    String route(String path) {
        if (path.equals("/api/auth/login") || path.equals("/api/auth/register")) return service("AUTH", 8081);
        if (under(path, "/api/accounts") || under(path, "/api/admin/accounts")) return service("ACCOUNT", 8082);
        if (under(path, "/api/transfers") || under(path, "/api/admin/transfers")) return service("TRANSFER", 8083);
        if (under(path, "/api/notifications")) return service("NOTIFICATION", 8085);
        if (under(path, "/api/admin/reconciliation")) return service("RECONCILIATION", 8086);
        throw new ApiException(HttpStatus.NOT_FOUND, "API route not found");
    }
    private boolean under(String path, String prefix) { return path.equals(prefix) || path.startsWith(prefix + "/"); }
    private String service(String name, int port) {
        return environment.getProperty(name + "_SERVICE_URL", "http://localhost:" + port);
    }
}
