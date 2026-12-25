package com.payflow.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.payflow.common.ApiException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

/** Aggregates only allowlisted public APIs and rewrites server URLs to the gateway. */
@RestController
public class DocumentationController {
    private static final Map<String, Integer> SERVICES = Map.of("auth", 8081, "account", 8082,
        "transfer", 8083, "notification", 8085, "reconciliation", 8086);
    private final Environment environment;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    public DocumentationController(Environment environment, ObjectMapper json) {
        this.environment = environment; this.json = json;
    }
    @GetMapping(value = "/v3/api-docs/{service}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ObjectNode documentation(@PathVariable String service) {
        Integer port = SERVICES.get(service);
        if (port == null) throw new ApiException(HttpStatus.NOT_FOUND, "Unknown API documentation");
        String base = environment.getProperty(service.toUpperCase(java.util.Locale.ROOT) + "_SERVICE_URL", "http://localhost:" + port);
        try {
            var response = http.send(HttpRequest.newBuilder(URI.create(base + "/v3/api-docs"))
                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Service documentation unavailable");
            var node = json.readTree(response.body());
            if (!(node instanceof ObjectNode document)) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Invalid service documentation");
            document.set("servers", json.valueToTree(List.of(Map.of("url", "/"))));
            if (document.get("paths") instanceof ObjectNode paths) {
                var internal = new java.util.ArrayList<String>();
                paths.fieldNames().forEachRemaining(path -> { if (!path.startsWith("/api/")) internal.add(path); });
                paths.remove(internal);
            }
            return document;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Documentation request interrupted");
        } catch (IOException ex) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Service documentation unavailable");
        }
    }
}
