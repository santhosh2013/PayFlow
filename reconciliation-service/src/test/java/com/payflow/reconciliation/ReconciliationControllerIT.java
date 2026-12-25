package com.payflow.reconciliation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.common.ApiException;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.PostgreSQLContainer;
import static org.assertj.core.api.Assertions.*;

/** Reconciliation calls real HTTP endpoints and persists its own reports in PostgreSQL. */
class ReconciliationControllerIT {
    static PostgreSQLContainer<?> postgres;
    static JdbcTemplate db;
    static String schema;
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    HttpServer server;
    ReconciliationController controller;
    List<ReconciliationController.Transfer> transfers;
    Map<UUID, List<ReconciliationController.Entry>> entries;
    int downstreamStatus;

    @BeforeAll static void database() {
        String url = System.getenv("PAYFLOW_TEST_DB_URL");
        String user = System.getenv("PAYFLOW_TEST_DB_USER"), password = System.getenv("PAYFLOW_TEST_DB_PASSWORD");
        if (url == null || url.isBlank()) {
            postgres = new PostgreSQLContainer<>("postgres:17-alpine");
            postgres.start(); url = postgres.getJdbcUrl(); user = postgres.getUsername(); password = postgres.getPassword();
        }
        schema = "test_reconcile_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(new DriverManagerDataSource(url, user, password)).execute("CREATE SCHEMA " + schema);
        var dataSource = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, user, password);
        db = new JdbcTemplate(dataSource);
        Flyway.configure().dataSource(dataSource).defaultSchema(schema).locations("classpath:db/migration").load().migrate();
    }
    @AfterAll static void close() {
        if (db != null) db.execute("DROP SCHEMA " + schema + " CASCADE");
        if (postgres != null) postgres.stop();
    }
    @BeforeEach void downstream() throws Exception {
        transfers = new ArrayList<>(); entries = new HashMap<>(); downstreamStatus = 200;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            Object response = Map.of();
            if (path.endsWith("/audit")) response = transfers;
            else if (path.startsWith("/internal/ledger/transfers/")) {
                response = entries.getOrDefault(UUID.fromString(path.substring(path.lastIndexOf('/') + 1)), List.of());
            }
            byte[] body = json.writeValueAsString(response).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(downstreamStatus, body.length);
            try (var output = exchange.getResponseBody()) { output.write(body); }
        });
        server.start(); String base = "http://127.0.0.1:" + server.getAddress().getPort();
        controller = new ReconciliationController(db, RestClient.create(), json, base, base);
    }
    @AfterEach void stop() { if (server != null) server.stop(0); }
    ReconciliationController.Transfer transfer(String state) {
        var transfer = new ReconciliationController.Transfer(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), BigDecimal.TEN, state, null, "2026-01-01T00:00:00Z");
        transfers.add(transfer); return transfer;
    }
    List<ReconciliationController.Entry> balanced(ReconciliationController.Transfer t) {
        return List.of(new ReconciliationController.Entry(UUID.randomUUID(), t.id(), t.sourceAccountId(), "DEBIT", t.amount()),
            new ReconciliationController.Entry(UUID.randomUUID(), t.id(), t.destinationAccountId(), "CREDIT", t.amount()));
    }
    @Test void cleanReportRequiresMatchingAccountsAmountsDirectionsAndTransfer() {
        var complete = transfer("COMPLETED"); entries.put(complete.id(), balanced(complete)); transfer("FAILED");
        var result = controller.run();
        assertThat(result).containsEntry("status", "CLEAN").containsEntry("examined", 2);
        assertThat(db.queryForObject("SELECT status FROM reconciliation_records WHERE id=?", String.class, result.get("id"))).isEqualTo("CLEAN");
    }
    @Test void missingLedgerWrongAmountsAndIncompleteSagasBecomePersistedFindings() {
        var missing = transfer("COMPLETED");
        var wrong = transfer("COMPLETED"); var records = balanced(wrong);
        entries.put(wrong.id(), List.of(records.getFirst(),
            new ReconciliationController.Entry(UUID.randomUUID(), wrong.id(), wrong.destinationAccountId(), "CREDIT", BigDecimal.ONE)));
        var pending = transfer("DEBITED");
        var result = controller.run();
        assertThat(result).containsEntry("status", "FINDINGS").containsEntry("examined", 3);
        String persisted = db.queryForObject("SELECT findings::text FROM reconciliation_records WHERE id=?", String.class, result.get("id"));
        assertThat(persisted).contains("LEDGER_MISMATCH", "INCOMPLETE", missing.id().toString(), wrong.id().toString(), pending.id().toString());
    }
    @Test void unavailableDownstreamRecordsFailedRunRatherThanClean() {
        downstreamStatus = 503;
        assertThatThrownBy(() -> controller.run()).isInstanceOfSatisfying(ApiException.class,
            ex -> assertThat(ex.status().value()).isEqualTo(503));
        assertThat(db.queryForObject("SELECT count(*) FROM reconciliation_records WHERE status='FAILED' AND finished_at IS NOT NULL",
            Integer.class)).isPositive();
    }
    @Test void balanceCheckRejectsDuplicateDirectionWrongTransferAndWrongAccount() {
        var t = transfer("COMPLETED"); var valid = balanced(t);
        assertThat(ReconciliationController.balanced(t, valid.toArray(ReconciliationController.Entry[]::new))).isTrue();
        assertThat(ReconciliationController.balanced(t, new ReconciliationController.Entry[] {valid.getFirst(), valid.getFirst()})).isFalse();
        assertThat(ReconciliationController.balanced(t, new ReconciliationController.Entry[] {valid.getFirst(),
            new ReconciliationController.Entry(UUID.randomUUID(), UUID.randomUUID(), t.destinationAccountId(), "CREDIT", BigDecimal.TEN)})).isFalse();
        assertThat(ReconciliationController.balanced(t, new ReconciliationController.Entry[] {valid.getFirst(),
            new ReconciliationController.Entry(UUID.randomUUID(), t.id(), t.sourceAccountId(), "CREDIT", BigDecimal.TEN)})).isFalse();
    }
}
