package com.payflow.common;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.*;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.*;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.client.RestClient;
import java.net.http.HttpClient;
import java.math.BigDecimal;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;

/** Stateless authentication, internal-call isolation, and bounded HTTP clients. */
@Configuration
@EnableMethodSecurity
public class CommonConfiguration {
    @Bean
    Jackson2ObjectMapperBuilderCustomizer exactMoneyJson() {
        return builder -> builder.serializerByType(BigDecimal.class, ToStringSerializer.instance);
    }

    @Bean
    SecretKey jwtKey(@Value("${JWT_SECRET}") String encoded) {
        byte[] bytes = Base64.getDecoder().decode(encoded);
        if (bytes.length < 32) throw new IllegalArgumentException("JWT_SECRET must contain at least 32 random bytes");
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    @Bean
    JwtDecoder jwtDecoder(SecretKey key) {
        var decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        OAuth2TokenValidator<Jwt> audience = jwt -> jwt.getAudience().contains("payflow-api")
            ? OAuth2TokenValidatorResult.success()
            : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
        OAuth2TokenValidator<Jwt> subject = jwt -> {
            try {
                UUID.fromString(jwt.getSubject());
                return OAuth2TokenValidatorResult.success();
            } catch (IllegalArgumentException | NullPointerException ex) {
                return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
            }
        };
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
            JwtValidators.createDefaultWithIssuer("payflow"), audience, subject));
        return decoder;
    }

    @Bean @Order(1)
    SecurityFilterChain internal(HttpSecurity http, @Value("${INTERNAL_API_KEY}") String secret) throws Exception {
        if (secret.length() < 32) throw new IllegalArgumentException("INTERNAL_API_KEY must be at least 32 characters");
        var filter = new OncePerRequestFilter() {
            @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                                       FilterChain chain) throws ServletException, IOException {
                String provided = request.getHeader("X-Internal-Key");
                if (provided == null || !MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8),
                        provided.getBytes(StandardCharsets.UTF_8))) {
                    response.sendError(401);
                    return;
                }
                var context = SecurityContextHolder.createEmptyContext();
                context.setAuthentication(new UsernamePasswordAuthenticationToken("service", null,
                    List.of(new SimpleGrantedAuthority("ROLE_INTERNAL"))));
                SecurityContextHolder.setContext(context);
                chain.doFilter(request, response);
            }
        };
        return http.securityMatcher("/internal/**").csrf(c -> c.disable())
            .sessionManagement(c -> c.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(c -> c.anyRequest().hasRole("INTERNAL"))
            .addFilterBefore(filter, UsernamePasswordAuthenticationFilter.class).build();
    }

    @Bean @Order(2)
    SecurityFilterChain publicApi(HttpSecurity http) throws Exception {
        var authorities = new JwtGrantedAuthoritiesConverter();
        authorities.setAuthoritiesClaimName("roles");
        authorities.setAuthorityPrefix("ROLE_");
        var converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(authorities);
        return http.csrf(c -> c.disable()).cors(c -> {})
            .sessionManagement(c -> c.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(c -> c
                .requestMatchers("/api/auth/register", "/api/auth/login", "/actuator/health/**",
                    "/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                .requestMatchers("/api/admin/**", "/actuator/**").hasRole("ADMIN")
                .anyRequest().authenticated())
            .oauth2ResourceServer(c -> c.jwt(j -> j.jwtAuthenticationConverter(converter))).build();
    }

    @Bean
    CorsConfigurationSource cors(@Value("${CORS_ALLOWED_ORIGINS:http://localhost:3000}") String origins) {
        var config = new CorsConfiguration();
        var allowed = Arrays.stream(origins.split(",")).map(String::trim).toList();
        if (allowed.contains("*")) throw new IllegalArgumentException("Wildcard CORS origins are forbidden");
        config.setAllowedOrigins(allowed);
        config.setAllowedMethods(List.of("GET", "POST", "OPTIONS"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key", "X-Correlation-ID"));
        config.setExposedHeaders(List.of("X-Correlation-ID", "Retry-After"));
        var source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }

    @Bean
    RestClient internalClient(@Value("${INTERNAL_API_KEY}") String key) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build());
        factory.setReadTimeout(Duration.ofSeconds(5));
        return RestClient.builder().requestFactory(factory).defaultHeader("X-Internal-Key", key)
            .requestInterceptor((request, body, execution) -> {
                String correlation = MDC.get("correlationId");
                if (correlation != null) request.getHeaders().set("X-Correlation-ID", correlation);
                return execution.execute(request, body);
            }).build();
    }

    @Bean
    OncePerRequestFilter correlationFilter() {
        return new OncePerRequestFilter() {
            @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                                       FilterChain chain) throws ServletException, IOException {
                String value = request.getHeader("X-Correlation-ID");
                String id = value != null && value.matches("[A-Za-z0-9-]{1,64}") ? value : UUID.randomUUID().toString();
                MDC.put("correlationId", id);
                response.setHeader("X-Correlation-ID", id);
                try { chain.doFilter(request, response); } finally { MDC.remove("correlationId"); }
            }
        };
    }
}
