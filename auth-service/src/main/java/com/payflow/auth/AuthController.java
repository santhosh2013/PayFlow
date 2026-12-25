package com.payflow.auth;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.payflow.common.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import javax.crypto.SecretKey;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.web.bind.annotation.*;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;

/** Registration, password authentication, and short-lived access tokens. */
@RestController @RequestMapping("/api/auth")
public class AuthController implements ApplicationRunner {
    private static final long TOKEN_SECONDS = 900;
    private final Users users;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(12);
    private final JwtEncoder tokens;
    private final String dummyHash;
    private final String adminEmail;
    private final String adminPassword;

    public AuthController(Users users, SecretKey key,
            @Value("${ADMIN_EMAIL:}") String adminEmail, @Value("${ADMIN_PASSWORD:}") String adminPassword) {
        this.users = users;
        this.tokens = new NimbusJwtEncoder(new ImmutableSecret<>(key));
        this.dummyHash = encoder.encode(UUID.randomUUID().toString());
        this.adminEmail = adminEmail;
        this.adminPassword = adminPassword;
    }
    public record Credentials(@NotBlank @Email @Size(max = 254) String email,
                              @NotBlank @Size(min = 12, max = 72) String password) {}

    @PostMapping("/register") @ResponseStatus(HttpStatus.CREATED) @SecurityRequirements
    public Map<String, Object> register(@Valid @RequestBody Credentials request) {
        validatePassword(request.password());
        var user = new User(normalize(request.email()), encoder.encode(request.password()), "CUSTOMER");
        try { users.saveAndFlush(user); }
        catch (DataIntegrityViolationException ex) { throw new ApiException(HttpStatus.CONFLICT, "Registration cannot be completed for this email"); }
        return view(user);
    }

    @PostMapping("/login") @SecurityRequirements
    public Map<String, Object> login(@Valid @RequestBody Credentials request) {
        validatePassword(request.password());
        var user = users.findByEmail(normalize(request.email()));
        boolean matches = encoder.matches(request.password(), user.map(u -> u.passwordHash).orElse(dummyHash));
        if (!matches || user.isEmpty()) throw new ApiException(HttpStatus.UNAUTHORIZED, "Invalid credentials");
        var identity = user.orElseThrow();
        var now = Instant.now();
        var claims = JwtClaimsSet.builder().issuer("payflow").audience(List.of("payflow-api"))
            .subject(identity.id.toString()).issuedAt(now).expiresAt(now.plusSeconds(TOKEN_SECONDS))
            .claim("roles", List.copyOf(identity.roles)).id(UUID.randomUUID().toString()).build();
        var token = tokens.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims));
        return Map.of("accessToken", token.getTokenValue(), "tokenType", "Bearer", "expiresIn", TOKEN_SECONDS,
            "user", view(identity));
    }

    @Override public void run(ApplicationArguments args) {
        if (adminEmail.isBlank() && adminPassword.isBlank()) return;
        if (adminEmail.isBlank() || adminPassword.isBlank()) throw new IllegalStateException("Both administrator bootstrap settings are required");
        validatePassword(adminPassword);
        String email = normalize(adminEmail);
        var existing = users.findByEmail(email);
        if (existing.isPresent()) {
            if (!existing.orElseThrow().roles.contains("ADMIN")) throw new IllegalStateException("Bootstrap identity already exists without administrator role");
            return;
        }
        try { users.saveAndFlush(new User(email, encoder.encode(adminPassword), "ADMIN")); }
        catch (DataIntegrityViolationException ex) {
            if (!users.findByEmail(email).map(u -> u.roles.contains("ADMIN")).orElse(false)) throw ex;
        }
    }
    static void validatePassword(String password) {
        int length = password.getBytes(StandardCharsets.UTF_8).length;
        if (length < 12 || length > 72) throw new ApiException(HttpStatus.BAD_REQUEST, "Password must contain 12-72 UTF-8 bytes");
    }
    static String normalize(String email) { return email.strip().toLowerCase(Locale.ROOT); }
    private Map<String, Object> view(User user) {
        return Map.of("id", user.id, "email", user.email, "roles", List.copyOf(user.roles));
    }
}
