package com.payflow.transfer;

import com.payflow.common.Domain;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

/** Public lifecycle APIs and bounded reconciliation hooks. */
@RestController
public class TransferController {
    private final TransferService service;
    public TransferController(TransferService service) { this.service = service; }
    @PostMapping("/api/transfers") @ResponseStatus(HttpStatus.ACCEPTED)
    TransferService.Transfer create(@AuthenticationPrincipal Jwt jwt, @RequestHeader("Idempotency-Key") String key,
                                     @RequestBody TransferService.Payment request) {
        return service.initiate(Domain.user(jwt), key, request);
    }
    @GetMapping("/api/transfers/{id}")
    TransferService.Transfer get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        var transfer = service.get(id);
        Domain.owner(jwt, transfer.customerId());
        return transfer;
    }
    @GetMapping("/api/admin/transfers")
    Map<String, Object> list(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return Domain.page(service.list(page, size), page, size);
    }
    @PostMapping("/internal/transfers/reconcile")
    Map<String, Object> reconcile() { return Map.of("examined", service.recover()); }
    @GetMapping("/internal/transfers/audit")
    List<TransferService.Transfer> audit(@RequestParam(defaultValue = "0") int page,
                                       @RequestParam(defaultValue = "100") int size) { return service.audit(page, size); }
}
