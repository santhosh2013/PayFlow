package com.payflow.account;

import com.payflow.common.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

/** Ownership-enforced public APIs and authenticated service operations. */
@RestController
public class AccountController {
    private final AccountService accounts;
    public AccountController(AccountService accounts) { this.accounts = accounts; }
    public record Create(@NotBlank @Size(max = 80) String name) {}
    public record Funding(@NotNull BigDecimal amount) {}
    public record Operation(@NotNull UUID transferId, @NotBlank String kind, @NotNull BigDecimal amount, UUID ownerId) {}

    @PostMapping("/api/accounts") @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Create request) {
        return accounts.create(Domain.user(jwt), request.name());
    }
    @GetMapping("/api/accounts")
    Map<String, Object> list(@AuthenticationPrincipal Jwt jwt, @RequestParam(defaultValue = "0") int page,
                             @RequestParam(defaultValue = "20") int size) {
        return Domain.page(accounts.list(Domain.user(jwt), page, size), page, size);
    }
    @GetMapping({"/api/accounts/{id}", "/api/accounts/{id}/balance"})
    Map<String, Object> get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        var account = accounts.get(id);
        Domain.owner(jwt, account.get("ownerId"));
        return account;
    }
    @GetMapping("/api/accounts/{id}/transactions")
    Map<String, Object> history(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        Domain.owner(jwt, accounts.get(id).get("ownerId"));
        return Domain.page(accounts.history(id, page, size), page, size);
    }
    @PostMapping("/api/admin/accounts/{id}/fund") @PreAuthorize("hasRole('ADMIN')")
    Map<String, Object> fund(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") String key, @Valid @RequestBody Funding request) {
        UUID operation = UUID.nameUUIDFromBytes(("fund:" + jwt.getSubject() + ":" + Domain.key(key))
            .getBytes(StandardCharsets.UTF_8));
        return accounts.operate(id, operation, "FUND", request.amount(), Domain.user(jwt));
    }
    @GetMapping("/internal/accounts/{id}")
    Map<String, Object> internalGet(@PathVariable UUID id) { return accounts.get(id); }
    @PostMapping("/internal/accounts/{id}/operations")
    Map<String, Object> operation(@PathVariable UUID id, @Valid @RequestBody Operation request) {
        if (!Set.of("DEBIT", "CREDIT", "REFUND").contains(request.kind())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Invalid internal operation");
        }
        return accounts.operate(id, request.transferId(), request.kind(), request.amount(), request.ownerId());
    }
}
