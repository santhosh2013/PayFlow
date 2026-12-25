package com.payflow.common;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.*;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.*;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Runs the production security filter chains using genuinely signed JWTs. */
@SpringJUnitConfig(SecurityConfigurationTest.Config.class)
@WebAppConfiguration
class SecurityConfigurationTest {
    static final byte[] KEY = randomKey();
    static final String INTERNAL_KEY = UUID.randomUUID().toString() + UUID.randomUUID();
    @Autowired WebApplicationContext context;
    MockMvc mvc;
    static byte[] randomKey() { byte[] bytes = new byte[32]; new SecureRandom().nextBytes(bytes); return bytes; }
    @DynamicPropertySource static void secrets(DynamicPropertyRegistry properties) {
        properties.add("JWT_SECRET", () -> Base64.getEncoder().encodeToString(KEY));
        properties.add("INTERNAL_API_KEY", () -> INTERNAL_KEY);
    }
    @Configuration @EnableWebMvc @EnableWebSecurity @Import(CommonConfiguration.class)
    static class Config {
        @Bean Endpoints endpoints() { return new Endpoints(); }
    }
    @RestController static class Endpoints {
        @GetMapping({"/api/accounts", "/api/admin/accounts", "/internal/accounts", "/api/auth/login"})
        String success() { return "ok"; }
    }
    @BeforeEach void setup() { mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build(); }
    String token(String role, String issuer, String audience, String subject, Instant expires, byte[] signingKey) {
        var claims = JwtClaimsSet.builder().issuer(issuer).audience(List.of(audience)).subject(subject)
            .issuedAt(Instant.now().minusSeconds(180)).expiresAt(expires).claim("roles", List.of(role)).build();
        return new NimbusJwtEncoder(new ImmutableSecret<>(new SecretKeySpec(signingKey, "HmacSHA256")))
            .encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }
    String valid(String role) {
        return token(role, "payflow", "payflow-api", UUID.randomUUID().toString(), Instant.now().plusSeconds(300), KEY);
    }
    @Test void publicLoginIsAllowedAndProtectedApiRequiresAuthentication() throws Exception {
        mvc.perform(get("/api/auth/login")).andExpect(status().isOk());
        mvc.perform(get("/api/accounts")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/accounts").header("Authorization", "Bearer malformed")).andExpect(status().isUnauthorized());
    }
    @Test void customerCannotAccessAdminButAdminCan() throws Exception {
        mvc.perform(get("/api/accounts").header("Authorization", "Bearer " + valid("CUSTOMER"))).andExpect(status().isOk());
        mvc.perform(get("/api/admin/accounts").header("Authorization", "Bearer " + valid("CUSTOMER"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/accounts").header("Authorization", "Bearer " + valid("ADMIN"))).andExpect(status().isOk());
    }
    @Test void invalidSignatureIssuerAudienceSubjectAndExpiredTokensAreRejected() throws Exception {
        Instant future = Instant.now().plusSeconds(300); String subject = UUID.randomUUID().toString();
        for (String invalid : List.of(
                token("ADMIN", "payflow", "payflow-api", subject, future, randomKey()),
                token("ADMIN", "another-issuer", "payflow-api", subject, future, KEY),
                token("ADMIN", "payflow", "another-api", subject, future, KEY),
                token("ADMIN", "payflow", "payflow-api", "not-a-uuid", future, KEY),
                token("ADMIN", "payflow", "payflow-api", subject, Instant.now().minusSeconds(120), KEY))) {
            mvc.perform(get("/api/admin/accounts").header("Authorization", "Bearer " + invalid)).andExpect(status().isUnauthorized());
        }
    }
    @Test void internalCredentialIsRequiredAndCannotAuthenticatePublicApi() throws Exception {
        mvc.perform(get("/internal/accounts").header("Authorization", "Bearer " + valid("ADMIN"))).andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/accounts").header("X-Internal-Key", "invalid")).andExpect(status().isUnauthorized());
        mvc.perform(get("/internal/accounts").header("X-Internal-Key", INTERNAL_KEY)).andExpect(status().isOk());
        mvc.perform(get("/api/admin/accounts").header("X-Internal-Key", INTERNAL_KEY)).andExpect(status().isUnauthorized());
    }
}
