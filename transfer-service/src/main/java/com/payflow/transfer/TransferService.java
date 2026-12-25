package com.payflow.transfer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.common.*;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.*;

/** Durable orchestrator: each external effect is replayable after a lost acknowledgment. */
@Service
public class TransferService {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final RestClient client;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final String accounts;
    private final String ledger;
    private final CircuitBreaker breaker = CircuitBreaker.ofDefaults("payment-downstream");

    public TransferService(JdbcTemplate db, TransactionTemplate tx, RestClient client, ObjectMapper json,
            MeterRegistry metrics, @Value("${ACCOUNT_SERVICE_URL:http://localhost:8082}") String accounts,
            @Value("${LEDGER_SERVICE_URL:http://localhost:8084}") String ledger) {
        this.db = db; this.tx = tx; this.client = client; this.json = json;
        this.metrics = metrics; this.accounts = accounts; this.ledger = ledger;
    }
    public record Account(UUID id, UUID ownerId, String accountNumber, String name, String currency,
                          String status, BigDecimal availableBalance, BigDecimal ledgerBalance) {}
    public record Payment(UUID sourceAccountId, UUID destinationAccountId, BigDecimal amount) {}
    public record Transfer(UUID id, UUID customerId, UUID sourceAccountId, UUID destinationAccountId,
                           BigDecimal amount, String status, String lastError, Instant createdAt) {}

    public Transfer initiate(UUID customer, String rawKey, Payment request) {
        String key = Domain.key(rawKey);
        BigDecimal amount = Domain.money(request.amount());
        if (request.sourceAccountId() == null || request.destinationAccountId() == null
                || request.sourceAccountId().equals(request.destinationAccountId())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Different source and destination accounts are required");
        }
        String fingerprint = request.sourceAccountId() + ":" + request.destinationAccountId() + ":" + amount.toPlainString();
        return Objects.requireNonNull(tx.execute(status -> {
            db.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?,0)) IS NULL",
                Boolean.class, customer + ":" + key);
            var existing = db.queryForList("SELECT * FROM idempotency_records WHERE customer_id=? AND request_key=?", customer, key);
            if (!existing.isEmpty()) {
                if (!fingerprint.equals(existing.getFirst().get("fingerprint"))) {
                    throw new ApiException(HttpStatus.CONFLICT, "Idempotency key already belongs to a different request");
                }
                return get((UUID) existing.getFirst().get("transfer_id"));
            }
            Account source = account(request.sourceAccountId());
            if (!customer.equals(source.ownerId())) throw new ApiException(HttpStatus.FORBIDDEN, "Source account access denied");
            Account destination = account(request.destinationAccountId());
            if (!"ACTIVE".equals(source.status()) || !"ACTIVE".equals(destination.status())) {
                throw new ApiException(HttpStatus.CONFLICT, "Both accounts must be active");
            }
            if (!"USD".equals(source.currency()) || !"USD".equals(destination.currency())) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "Only USD transfers are supported");
            }
            // This is an early UX check; only the account service's locked debit authorizes spending.
            if (source.availableBalance().compareTo(amount) < 0) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "Insufficient available balance");
            }
            UUID id = UUID.randomUUID();
            db.update("""
                INSERT INTO transfers(id,customer_id,source_account_id,destination_account_id,amount,status)
                VALUES (?,?,?,?,?,'PENDING')
                """, id, customer, request.sourceAccountId(), request.destinationAccountId(), amount);
            db.update("INSERT INTO saga_states(transfer_id,state) VALUES (?,'PENDING')", id);
            db.update("INSERT INTO transfer_history(id,transfer_id,state) VALUES (?,?,'PENDING')", UUID.randomUUID(), id);
            db.update("INSERT INTO idempotency_records(customer_id,request_key,fingerprint,transfer_id) VALUES (?,?,?,?)",
                customer, key, fingerprint, id);
            return get(id);
        }));
    }
    private Account account(UUID id) {
        try {
            return Objects.requireNonNull(client.get().uri(accounts + "/internal/accounts/" + id).retrieve().body(Account.class));
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().value() == 404) throw new ApiException(HttpStatus.NOT_FOUND, "Account not found");
            throw ex;
        }
    }
    public Transfer get(UUID id) {
        var rows = db.query("SELECT * FROM transfers WHERE id=?", (rs, n) -> new Transfer(
            rs.getObject("id", UUID.class), rs.getObject("customer_id", UUID.class),
            rs.getObject("source_account_id", UUID.class), rs.getObject("destination_account_id", UUID.class),
            rs.getBigDecimal("amount"), rs.getString("status"), rs.getString("last_error"),
            rs.getTimestamp("created_at").toInstant()), id);
        if (rows.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "Transfer not found");
        return rows.getFirst();
    }
    public List<Transfer> list(int page, int size) {
        return db.queryForList("SELECT id FROM transfers ORDER BY created_at DESC,id LIMIT ? OFFSET ?",
            Domain.size(size), Domain.offset(page, size)).stream().map(row -> get((UUID) row.get("id"))).toList();
    }
    public List<Transfer> audit(int page, int size) { return list(page, size); }

    public int recover() {
        var ids = db.queryForList("""
            SELECT transfer_id FROM saga_states WHERE state NOT IN ('COMPLETED','FAILED')
            AND next_attempt_at<=now() ORDER BY next_attempt_at,transfer_id LIMIT 50
            """, UUID.class);
        for (UUID id : ids) tx.executeWithoutResult(status -> advance(id));
        return ids.size();
    }
    void advance(UUID id) {
        var rows = db.queryForList("""
            SELECT * FROM saga_states WHERE transfer_id=? AND next_attempt_at<=now()
            AND state NOT IN ('COMPLETED','FAILED') FOR UPDATE SKIP LOCKED
            """, id);
        if (rows.isEmpty()) return;
        var saga = rows.getFirst();
        Transfer transfer = get(id);
        String state = (String) saga.get("state");
        try {
            switch (state) {
                case "PENDING" -> {
                    operation(transfer, "DEBIT", transfer.sourceAccountId());
                    transition(id, "DEBITED", null);
                }
                case "DEBITED" -> {
                    operation(transfer, "CREDIT", transfer.destinationAccountId());
                    transition(id, "CREDITED", null);
                }
                case "CREDITED" -> {
                    breaker.executeRunnable(() -> client.post().uri(ledger + "/internal/ledger/postings")
                        .body(Map.of("transferId", id, "sourceAccountId", transfer.sourceAccountId(),
                            "destinationAccountId", transfer.destinationAccountId(), "amount", transfer.amount()))
                        .retrieve().toBodilessEntity());
                    complete(transfer);
                }
                case "COMPENSATING" -> {
                    operation(transfer, "REFUND", transfer.sourceAccountId());
                    transition(id, "FAILED", "Destination rejected; source debit refunded");
                    metrics.counter("payflow.transfers.failed", "reason", "compensated").increment();
                }
                default -> throw new IllegalStateException("Unknown durable saga state");
            }
        } catch (RestClientResponseException ex) {
            int code = ex.getStatusCode().value();
            boolean definitive = Set.of(400, 404, 409, 422).contains(code);
            if ("PENDING".equals(state) && (definitive || code == 403)) {
                transition(id, "FAILED", "Debit rejected: HTTP " + code);
                metrics.counter("payflow.transfers.failed", "reason", "debit").increment();
            } else if ("DEBITED".equals(state) && definitive) {
                transition(id, "COMPENSATING", "Credit rejected: HTTP " + code);
            } else retry(id, ((Number) saga.get("attempts")).intValue(), "Downstream HTTP " + code);
        } catch (ResourceAccessException | CallNotPermittedException ex) {
            retry(id, ((Number) saga.get("attempts")).intValue(), "Downstream unavailable or acknowledgment uncertain");
        }
    }
    private void operation(Transfer transfer, String kind, UUID account) {
        breaker.executeRunnable(() -> client.post().uri(accounts + "/internal/accounts/" + account + "/operations")
            .body(Map.of("transferId", transfer.id(), "kind", kind, "amount", transfer.amount(), "ownerId", transfer.customerId()))
            .retrieve().toBodilessEntity());
    }
    private void transition(UUID id, String state, String error) {
        db.update("UPDATE transfers SET status=?,last_error=?,updated_at=now() WHERE id=?", state, error, id);
        db.update("UPDATE saga_states SET state=?,attempts=0,next_attempt_at=now(),updated_at=now() WHERE transfer_id=?", state, id);
        db.update("INSERT INTO transfer_history(id,transfer_id,state,detail) VALUES (?,?,?,?)",
            UUID.randomUUID(), id, state, error);
    }
    private void retry(UUID id, int attempts, String reason) {
        int next = Math.min(attempts + 1, 1000000);
        long seconds = Math.min(60, 1L << Math.min(next, 6));
        db.update("UPDATE saga_states SET attempts=?,next_attempt_at=?,updated_at=now() WHERE transfer_id=?",
            next, Timestamp.from(Instant.now().plusSeconds(seconds)), id);
        db.update("UPDATE transfers SET last_error=?,updated_at=now() WHERE id=?", reason, id);
        metrics.counter("payflow.saga.retries").increment();
    }
    private void complete(Transfer transfer) {
        UUID eventId = UUID.randomUUID();
        var event = Map.of("eventId", eventId, "transferId", transfer.id(), "customerId", transfer.customerId(),
            "sourceAccountId", transfer.sourceAccountId(), "destinationAccountId", transfer.destinationAccountId(),
            "amount", transfer.amount(), "status", "COMPLETED", "occurredAt", Instant.now().toString());
        String payload;
        try { payload = json.writeValueAsString(event); }
        catch (JsonProcessingException ex) { throw new IllegalStateException("Cannot serialize completed transfer", ex); }
        transition(transfer.id(), "COMPLETED", null);
        db.update("INSERT INTO outbox_events(id,transfer_id,event_key,payload) VALUES (?,?,?,?::jsonb)",
            eventId, transfer.id(), transfer.sourceAccountId().toString(), payload);
        metrics.counter("payflow.transfers.completed").increment();
    }
}
