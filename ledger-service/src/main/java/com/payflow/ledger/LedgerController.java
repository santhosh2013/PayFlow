package com.payflow.ledger;

import com.payflow.common.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/** Posting uniqueness and database-enforced balancing apply even on message or HTTP replay. */
@RestController
public class LedgerController {
    private final JdbcTemplate db;
    public LedgerController(JdbcTemplate db) { this.db = db; }
    public record Posting(@NotNull UUID transferId, @NotNull UUID sourceAccountId,
                          @NotNull UUID destinationAccountId, @NotNull BigDecimal amount) {}
    @PostMapping("/internal/ledger/postings") @Transactional
    public Map<String, Object> post(@Valid @RequestBody Posting request) {
        var amount = Domain.money(request.amount());
        if (request.sourceAccountId().equals(request.destinationAccountId())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Posting accounts must differ");
        }
        db.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?,0)) IS NULL", Boolean.class,
            request.transferId().toString());
        var prior = db.queryForList("SELECT * FROM ledger_postings WHERE transfer_id=?", request.transferId());
        if (!prior.isEmpty()) {
            var row = prior.getFirst();
            if (!row.get("source_account_id").equals(request.sourceAccountId())
                    || !row.get("destination_account_id").equals(request.destinationAccountId())
                    || ((BigDecimal) row.get("amount")).compareTo(amount) != 0) {
                throw new ApiException(HttpStatus.CONFLICT, "Transfer already posted with different parameters");
            }
            return Map.of("transferId", request.transferId(), "posted", true);
        }
        db.update("INSERT INTO ledger_postings(transfer_id,source_account_id,destination_account_id,amount) VALUES (?,?,?,?)",
            request.transferId(), request.sourceAccountId(), request.destinationAccountId(), amount);
        db.update("INSERT INTO ledger_entries(id,transfer_id,account_id,direction,amount) VALUES (?,?,?,'DEBIT',?)",
            UUID.randomUUID(), request.transferId(), request.sourceAccountId(), amount);
        db.update("INSERT INTO ledger_entries(id,transfer_id,account_id,direction,amount) VALUES (?,?,?,'CREDIT',?)",
            UUID.randomUUID(), request.transferId(), request.destinationAccountId(), amount);
        return Map.of("transferId", request.transferId(), "posted", true);
    }
    @GetMapping("/internal/ledger/transfers/{id}")
    public List<Map<String, Object>> entries(@PathVariable UUID id) {
        return db.queryForList("""
            SELECT id,transfer_id AS "transferId",account_id AS "accountId",direction,amount
            FROM ledger_entries WHERE transfer_id=? ORDER BY direction
            """, id);
    }
    @GetMapping("/internal/ledger/audit")
    public List<Map<String, Object>> audit() {
        return db.queryForList("""
            SELECT p.transfer_id AS "transferId",count(e.id) AS "entryCount",
            coalesce(sum(CASE WHEN direction='DEBIT' THEN -e.amount ELSE e.amount END),0) AS imbalance
            FROM ledger_postings p LEFT JOIN ledger_entries e ON e.transfer_id=p.transfer_id
            GROUP BY p.transfer_id HAVING count(e.id)<>2 OR
            coalesce(sum(CASE WHEN direction='DEBIT' THEN -e.amount ELSE e.amount END),0)<>0
            ORDER BY p.transfer_id LIMIT 1000
            """);
    }
}
