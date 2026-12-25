package com.payflow.auth;

import com.payflow.common.ApiException;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Real password hashing and signed tokens, with only the repository boundary mocked. */
class AuthControllerTest {
    static Users users;
    static AuthController controller;
    static SecretKey key;
    static String password, hash;
    @BeforeAll static void setup() {
        byte[] bytes = new byte[32]; new SecureRandom().nextBytes(bytes);
        key = new SecretKeySpec(bytes, "HmacSHA256");
        password = UUID.randomUUID().toString();
        hash = new BCryptPasswordEncoder(12).encode(password);
        users = mock(Users.class); controller = new AuthController(users, key, "", "");
    }
    @BeforeEach void resetRepository() { reset(users); }
    @Test void unknownIdentityAndWrongPasswordBothReturnGenericUnauthorized() {
        when(users.findByEmail("missing@example.test")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> controller.login(new AuthController.Credentials("missing@example.test", password)))
            .isInstanceOfSatisfying(ApiException.class, ex -> {
                assertThat(ex.status().value()).isEqualTo(401); assertThat(ex.getMessage()).isEqualTo("Invalid credentials");
            });
        when(users.findByEmail("known@example.test")).thenReturn(Optional.of(new User("known@example.test", hash, "CUSTOMER")));
        assertThatThrownBy(() -> controller.login(new AuthController.Credentials("known@example.test", UUID.randomUUID().toString())))
            .isInstanceOfSatisfying(ApiException.class, ex -> {
                assertThat(ex.status().value()).isEqualTo(401); assertThat(ex.getMessage()).isEqualTo("Invalid credentials");
            });
    }
    @Test void loginIssuesVerifiableShortLivedTokenWithStoredRoles() {
        var user = new User("customer@example.test", hash, "CUSTOMER");
        when(users.findByEmail(user.email)).thenReturn(Optional.of(user));
        var result = controller.login(new AuthController.Credentials(" CUSTOMER@EXAMPLE.TEST ", password));
        var jwt = NimbusJwtDecoder.withSecretKey(key).build().decode((String) result.get("accessToken"));
        assertThat(jwt.getSubject()).isEqualTo(user.id.toString());
        assertThat(jwt.getClaimAsString("iss")).isEqualTo("payflow");
        assertThat(jwt.getAudience()).containsExactly("payflow-api");
        assertThat(jwt.getClaimAsStringList("roles")).containsExactly("CUSTOMER");
        assertThat(jwt.getExpiresAt().getEpochSecond() - jwt.getIssuedAt().getEpochSecond()).isEqualTo(900);
        assertThat(result).doesNotContainKeys("password", "passwordHash");
    }
    @Test void registrationAlwaysCreatesCustomerWithHashedPassword() {
        var response = controller.register(new AuthController.Credentials(" PERSON@EXAMPLE.TEST ", password));
        var saved = ArgumentCaptor.forClass(User.class);
        verify(users).saveAndFlush(saved.capture());
        assertThat(saved.getValue().roles).containsExactly("CUSTOMER");
        assertThat(saved.getValue().email).isEqualTo("person@example.test");
        assertThat(saved.getValue().passwordHash).isNotEqualTo(password);
        assertThat(new BCryptPasswordEncoder().matches(password, saved.getValue().passwordHash)).isTrue();
        assertThat(response).doesNotContainKeys("password", "passwordHash");
    }
    @Test void registrationRaceIsReportedAsConflict() {
        when(users.saveAndFlush(any(User.class))).thenThrow(new DataIntegrityViolationException("unique email"));
        assertThatThrownBy(() -> controller.register(new AuthController.Credentials("person@example.test", password)))
            .isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.status().value()).isEqualTo(409));
    }
    @Test void passwordByteLengthRejectsMultibyteBcryptTruncation() {
        assertThatThrownBy(() -> AuthController.validatePassword("é".repeat(37))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> AuthController.validatePassword("short")).isInstanceOf(ApiException.class);
        assertThatCode(() -> AuthController.validatePassword("é".repeat(36))).doesNotThrowAnyException();
    }
}
