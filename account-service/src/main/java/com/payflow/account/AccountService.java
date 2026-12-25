package com.payflow.account;

import com.payflow.common.*;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Row-locked account mutation and replay-safe financial operation journal. */
@Service
public class AccountService {
    private final JdbcTemplate db;
    public AccountService(JdbcTemplate db) { this.db = db; }

    public Map<String, Object> get(UUID id) {
        var rows = db.queryForList("SELECT * FROM accounts WHERE id=?", id);
        if (rows.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "Account not found");
        return view(rows.getFirst());
    }
    public List<Map<String, Object>> list(UUID owner, int page, int size) {
        return db.queryForList("SELECT * FROM accounts WHERE owner_id=? ORDER BY created_at,id LIMIT ? OFFSET ?",
            owner, Domain.size(size), Domain.offset(page, size)).stream().map(this::view).toList();
    }
    @Transactional
    public Map<String, Object> create(UUID owner, String name) {
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO accounts(id,owner_id,account_number,name) VALUES (?,?,?,?)",
            id, owner, "PF" + id.toString().replace("-", "").toUpperCase(Locale.ROOT), name);
        return get(id);
    }

    @Transactional
    public Map<String, Object> operate(UUID accountId, UUID transferId, String kind, BigDecimal rawAmount, UUID owner) {
        BigDecimal amount = Domain.money(rawAmount);
        if (!Set.of("DEBIT", "CREDIT", "REFUND", "FUND").contains(kind)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Unknown account operation");
        }
        // Serialize all retries for one transfer before any account lock, including a changed-account replay.
        db.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?,0)) IS NULL",
            Boolean.class, transferId.toString());
        var existing = db.queryForList("SELECT * FROM account_operations WHERE transfer_id=? AND kind=?", transferId, kind);
        if (!existing.isEmpty()) {
            var prior = existing.getFirst();
            if (!accountId.equals(prior.get("account_id"))
                    || amount.compareTo((BigDecimal) prior.get("amount")) != 0
                    || !Objects.equals(owner, prior.get("initiator_id"))) {
                throw new ApiException(HttpStatus.CONFLICT, "Operation identity reused with different parameters");
            }
            return Map.of("operationId", prior.get("id"), "applied", true);
        }
        var rows = db.queryForList("SELECT * FROM accounts WHERE id=? FOR UPDATE", accountId);
        if (rows.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "Account not found");
        var account = rows.getFirst();
        if ("DEBIT".equals(kind) && (owner == null || !owner.equals(account.get("owner_id")))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "Source account ownership does not match");
        }
        if (!"ACTIVE".equals(account.get("status")) && !"REFUND".equals(kind)) {
            throw new ApiException(HttpStatus.CONFLICT, "Account is not active");
        }
        if ("REFUND".equals(kind)) {
            Integer count = db.queryForObject("""
                SELECT count(*) FROM account_operations
                WHERE transfer_id=? AND kind='DEBIT' AND account_id=? AND amount=? AND initiator_id=?
                """, Integer.class, transferId, accountId, amount, owner);
            if (count == null || count != 1) throw new ApiException(HttpStatus.CONFLICT, "Matching debit is required for refund");
            Integer credits = db.queryForObject("SELECT count(*) FROM account_operations WHERE transfer_id=? AND kind='CREDIT'",
                Integer.class, transferId);
            if (credits != null && credits != 0) throw new ApiException(HttpStatus.CONFLICT, "Credited transfer cannot be refunded");
        }
        if ("CREDIT".equals(kind)) {
            Integer debits = db.queryForObject("""
                SELECT count(*) FROM account_operations WHERE transfer_id=? AND kind='DEBIT'
                AND amount=? AND initiator_id=? AND account_id<>?
                """, Integer.class, transferId, amount, owner, accountId);
            if (debits == null || debits != 1) {
                throw new ApiException(HttpStatus.CONFLICT, "Matching source debit is required for credit");
            }
            Integer refunds = db.queryForObject("SELECT count(*) FROM account_operations WHERE transfer_id=? AND kind='REFUND'",
                Integer.class, transferId);
            if (refunds != null && refunds != 0) throw new ApiException(HttpStatus.CONFLICT, "Refunded transfer cannot be credited");
        }
        BigDecimal balance = (BigDecimal) account.get("available_balance");
        BigDecimal next = "DEBIT".equals(kind) ? balance.subtract(amount) : balance.add(amount);
        if (next.signum() < 0) throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "Insufficient available balance");
        if (next.compareTo(Domain.MAX_AMOUNT) > 0) throw new ApiException(HttpStatus.CONFLICT, "Account balance limit exceeded");
        UUID operation = UUID.randomUUID();
        db.update("UPDATE accounts SET available_balance=?,ledger_balance=?,version=version+1,updated_at=now() WHERE id=?",
            next, next, accountId);
        db.update("""
            INSERT INTO account_operations(id,transfer_id,account_id,kind,amount,balance_after,initiator_id)
            VALUES (?,?,?,?,?,?,?)
            """, operation, transferId, accountId, kind, amount, next, owner);
        return Map.of("operationId", operation, "applied", true);
    }
    public List<Map<String, Object>> history(UUID id, int page, int size) {
        return db.queryForList("""
            SELECT id,transfer_id AS "transferId",kind,amount,balance_after AS "balanceAfter",
            created_at AS "createdAt" FROM account_operations WHERE account_id=?
            ORDER BY created_at DESC,id LIMIT ? OFFSET ?
            """, id, Domain.size(size), Domain.offset(page, size));
    }
    private Map<String, Object> view(Map<String, Object> row) {
        return Map.of("id", row.get("id"), "ownerId", row.get("owner_id"), "accountNumber", row.get("account_number"),
            "name", row.get("name"), "currency", row.get("currency"), "status", row.get("status"),
            "availableBalance", row.get("available_balance"), "ledgerBalance", row.get("ledger_balance"));
    }
}
