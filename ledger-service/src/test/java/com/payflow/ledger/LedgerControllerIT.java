package com.payflow.ledger;

import com.payflow.common.ApiException;
import java.math.BigDecimal;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import static org.assertj.core.api.Assertions.*;

/** Exercises deferred balancing and immutability in the actual PostgreSQL migration. */
class LedgerControllerIT {
    static PostgreSQLContainer<?> postgres;
    static JdbcTemplate db;
    static TransactionTemplate tx;
    static String schema;
    LedgerController controller;

    @BeforeAll static void database() {
        String url = System.getenv("PAYFLOW_TEST_DB_URL");
        String user = System.getenv("PAYFLOW_TEST_DB_USER"), password = System.getenv("PAYFLOW_TEST_DB_PASSWORD");
        if (url == null || url.isBlank()) {
            postgres = new PostgreSQLContainer<>("postgres:17-alpine");
            postgres.start(); url = postgres.getJdbcUrl(); user = postgres.getUsername(); password = postgres.getPassword();
        }
        schema = "test_ledger_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(new DriverManagerDataSource(url, user, password)).execute("CREATE SCHEMA " + schema);
        var dataSource = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, user, password);
        db = new JdbcTemplate(dataSource); tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        Flyway.configure().dataSource(dataSource).defaultSchema(schema).locations("classpath:db/migration").load().migrate();
    }
    @AfterAll static void close() {
        if (db != null) db.execute("DROP SCHEMA " + schema + " CASCADE");
        if (postgres != null) postgres.stop();
    }
    @BeforeEach void controller() { controller = new LedgerController(db); }
    LedgerController.Posting posting() {
        return new LedgerController.Posting(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("19.99"));
    }
    @Test void balancedPostingReplaysWithoutDuplicateEntriesAndConflictsOnChangedAmount() {
        var request = posting();
        var response = tx.execute(s -> controller.post(request));
        var replay = tx.execute(s -> controller.post(request));
        assertThat(replay).isEqualTo(response);
        assertThat(controller.entries(request.transferId())).hasSize(2);
        assertThat(controller.audit()).isEmpty();
        assertThatThrownBy(() -> tx.execute(s -> controller.post(new LedgerController.Posting(request.transferId(),
            request.sourceAccountId(), request.destinationAccountId(), BigDecimal.TEN)))).isInstanceOf(ApiException.class);
        assertThat(controller.entries(request.transferId())).hasSize(2);
    }
    @Test void deferredConstraintRejectsMissingEntryAtCommitAndRollsBackEverything() {
        var request = posting();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            insertPosting(request);
            insertEntry(request, request.sourceAccountId(), "DEBIT", request.amount());
        })).isInstanceOf(RuntimeException.class).hasStackTraceContaining("two matching balanced entries");
        assertThat(controller.entries(request.transferId())).isEmpty();
        assertThat(db.queryForObject("SELECT count(*) FROM ledger_postings WHERE transfer_id=?", Integer.class, request.transferId())).isZero();
    }
    @Test void equalAmountsOnWrongAccountsAreNotConsideredBalanced() {
        var request = posting();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            insertPosting(request);
            insertEntry(request, request.destinationAccountId(), "DEBIT", request.amount());
            insertEntry(request, request.sourceAccountId(), "CREDIT", request.amount());
        })).isInstanceOf(RuntimeException.class).hasStackTraceContaining("two matching balanced entries");
        assertThat(controller.entries(request.transferId())).isEmpty();
    }
    @Test void unequalAmountsAreRejectedAtCommit() {
        var request = posting();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            insertPosting(request);
            insertEntry(request, request.sourceAccountId(), "DEBIT", request.amount());
            insertEntry(request, request.destinationAccountId(), "CREDIT", BigDecimal.ONE);
        })).isInstanceOf(RuntimeException.class).hasStackTraceContaining("two matching balanced entries");
    }
    @Test void entriesAndPostingCannotBeUpdatedOrDeleted() {
        var request = posting(); tx.execute(s -> controller.post(request));
        for (String sql : new String[] {
            "UPDATE ledger_entries SET amount=1 WHERE transfer_id=?",
            "DELETE FROM ledger_entries WHERE transfer_id=?",
            "UPDATE ledger_postings SET amount=1 WHERE transfer_id=?",
            "DELETE FROM ledger_postings WHERE transfer_id=?" }) {
            assertThatThrownBy(() -> db.update(sql, request.transferId())).hasStackTraceContaining("Financial ledger is immutable");
        }
        assertThat(controller.entries(request.transferId())).hasSize(2);
    }
    void insertPosting(LedgerController.Posting p) {
        db.update("INSERT INTO ledger_postings(transfer_id,source_account_id,destination_account_id,amount) VALUES (?,?,?,?)",
            p.transferId(), p.sourceAccountId(), p.destinationAccountId(), p.amount());
    }
    void insertEntry(LedgerController.Posting p, UUID account, String kind, BigDecimal amount) {
        db.update("INSERT INTO ledger_entries(id,transfer_id,account_id,direction,amount) VALUES (?,?,?,?,?)",
            UUID.randomUUID(), p.transferId(), account, kind, amount);
    }
}
