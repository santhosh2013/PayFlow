package com.payflow.reconciliation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.common.*;
import java.math.BigDecimal;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.*;

/** Reports missing/mismatched ledger postings without editing another service's data. */
@RestController
public class ReconciliationController {
    private final JdbcTemplate db;
    private final RestClient http;
    private final ObjectMapper json;
    private final String transfers;
    private final String ledger;
    public ReconciliationController(JdbcTemplate db, RestClient http, ObjectMapper json,
            @Value("${TRANSFER_SERVICE_URL:http://localhost:8083}") String transfers,
            @Value("${LEDGER_SERVICE_URL:http://localhost:8084}") String ledger) {
        this.db = db; this.http = http; this.json = json; this.transfers = transfers; this.ledger = ledger;
    }
    public record Transfer(UUID id, UUID customerId, UUID sourceAccountId, UUID destinationAccountId,
                           BigDecimal amount, String status, String lastError, String createdAt) {}
    public record Entry(UUID id, UUID transferId, UUID accountId, String direction, BigDecimal amount) {}
    @PostMapping("/api/admin/reconciliation")
    public Map<String, Object> run() {
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO reconciliation_records(id,status) VALUES (?,'RUNNING')", id);
        var findings = new ArrayList<Map<String, Object>>();
        int examined = 0;
        try {
            http.post().uri(transfers + "/internal/transfers/reconcile").retrieve().toBodilessEntity();
            boolean more = true;
            for (int page = 0; page < 100 && more; page++) {
                Transfer[] batch = Objects.requireNonNull(http.get()
                    .uri(transfers + "/internal/transfers/audit?page=" + page + "&size=100").retrieve().body(Transfer[].class));
                more = batch.length == 100;
                for (var transfer : batch) {
                    examined++;
                    if (!Set.of("COMPLETED", "FAILED").contains(transfer.status())) {
                        findings.add(Map.of("transferId", transfer.id(), "type", "INCOMPLETE", "state", transfer.status()));
                    } else if ("COMPLETED".equals(transfer.status())) {
                        Entry[] entries = Objects.requireNonNull(http.get()
                            .uri(ledger + "/internal/ledger/transfers/" + transfer.id()).retrieve().body(Entry[].class));
                        if (!balanced(transfer, entries)) findings.add(Map.of("transferId", transfer.id(), "type", "LEDGER_MISMATCH"));
                    }
                }
            }
            String status = more ? "PARTIAL" : findings.isEmpty() ? "CLEAN" : "FINDINGS";
            db.update("UPDATE reconciliation_records SET status=?,examined=?,findings=?::jsonb,finished_at=now() WHERE id=?",
                status, examined, json.writeValueAsString(findings), id);
            return Map.of("id", id, "status", status, "examined", examined, "findings", findings);
        } catch (RestClientException ex) {
            db.update("UPDATE reconciliation_records SET status='FAILED',failure='Downstream unavailable',finished_at=now() WHERE id=?", id);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Reconciliation could not complete; failure report recorded");
        } catch (JsonProcessingException ex) {
            db.update("UPDATE reconciliation_records SET status='FAILED',failure='Report serialization failed',finished_at=now() WHERE id=?", id);
            throw new IllegalStateException("Could not persist reconciliation findings", ex);
        }
    }
    static boolean balanced(Transfer transfer, Entry[] entries) {
        if (entries.length != 2) return false;
        boolean debit = false, credit = false;
        for (Entry entry : entries) {
            if (!transfer.id().equals(entry.transferId()) || entry.amount() == null
                    || entry.amount().compareTo(transfer.amount()) != 0) return false;
            if ("DEBIT".equals(entry.direction()) && transfer.sourceAccountId().equals(entry.accountId())) debit = true;
            else if ("CREDIT".equals(entry.direction()) && transfer.destinationAccountId().equals(entry.accountId())) credit = true;
            else return false;
        }
        return debit && credit;
    }
    @GetMapping("/api/admin/reconciliation")
    public Map<String, Object> list(@RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        var reports = db.queryForList("""
            SELECT id,status,examined,findings::text AS findings,failure,created_at AS "createdAt",
            finished_at AS "finishedAt" FROM reconciliation_records ORDER BY created_at DESC,id LIMIT ? OFFSET ?
            """, Domain.size(size), Domain.offset(page, size));
        return Domain.page(reports, page, size);
    }
    @Scheduled(fixedDelayString = "${payflow.reconciliation-delay-ms:60000}", initialDelay = 60000)
    public void scheduled() {
        try { run(); }
        catch (ApiException ex) {
            LoggerFactory.getLogger(ReconciliationController.class).warn("Scheduled reconciliation unavailable; report persisted");
        }
    }
}
