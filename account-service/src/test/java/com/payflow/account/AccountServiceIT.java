package com.payflow.account;

import com.payflow.common.ApiException;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import static org.assertj.core.api.Assertions.*;

/** Real PostgreSQL verifies row locks, durable replay and credit/refund exclusion. */
class AccountServiceIT {
    static PostgreSQLContainer<?> postgres;
    static JdbcTemplate db;
    static TransactionTemplate tx;
    static String schema;
    AccountService service;
    UUID owner, source, destination;

    @BeforeAll static void database() {
        String url = System.getenv("PAYFLOW_TEST_DB_URL");
        String user = System.getenv("PAYFLOW_TEST_DB_USER"), password = System.getenv("PAYFLOW_TEST_DB_PASSWORD");
        if (url == null || url.isBlank()) {
            postgres = new PostgreSQLContainer<>("postgres:17-alpine");
            postgres.start(); url = postgres.getJdbcUrl(); user = postgres.getUsername(); password = postgres.getPassword();
        }
        schema = "test_account_" + UUID.randomUUID().toString().replace("-", "");
        var admin = new DriverManagerDataSource(url, user, password);
        new JdbcTemplate(admin).execute("CREATE SCHEMA " + schema);
        var dataSource = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, user, password);
        db = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        Flyway.configure().dataSource(dataSource).defaultSchema(schema).locations("classpath:db/migration").load().migrate();
    }
    @AfterAll static void close() {
        if (db != null) db.execute("DROP SCHEMA " + schema + " CASCADE");
        if (postgres != null) postgres.stop();
    }
    @BeforeEach void accounts() {
        service = new AccountService(db);
        owner = UUID.randomUUID();
        source = (UUID) tx.execute(s -> service.create(owner, "source")).get("id");
        destination = (UUID) tx.execute(s -> service.create(UUID.randomUUID(), "destination")).get("id");
        operation(source, UUID.randomUUID(), "FUND", "100.00");
    }
    Map<String, Object> operation(UUID account, UUID transfer, String kind, String amount) {
        return tx.execute(s -> service.operate(account, transfer, kind, new BigDecimal(amount), owner));
    }
    BigDecimal balance(UUID account) { return (BigDecimal) service.get(account).get("availableBalance"); }

    @Test void concurrentWithdrawalsCannotOverspend() throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) results.add(pool.submit(() -> {
                start.await();
                try { operation(source, UUID.randomUUID(), "DEBIT", "30"); return true; }
                catch (ApiException ex) { assertThat(ex.status().value()).isEqualTo(422); return false; }
            }));
            start.countDown();
            int succeeded = 0;
            for (var result : results) if (result.get(20, TimeUnit.SECONDS)) succeeded++;
            assertThat(succeeded).isEqualTo(3);
            assertThat(balance(source)).isEqualByComparingTo("10.00");
        }
    }
    @Test void replayReturnsSameOperationAndChangedParametersConflict() {
        UUID transfer = UUID.randomUUID();
        var first = operation(source, transfer, "DEBIT", "25");
        assertThat(operation(source, transfer, "DEBIT", "25.00")).isEqualTo(first);
        assertThatThrownBy(() -> operation(source, transfer, "DEBIT", "26")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> operation(destination, transfer, "DEBIT", "25")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> tx.execute(s -> service.operate(source, transfer, "DEBIT", new BigDecimal("25"), UUID.randomUUID())))
            .isInstanceOf(ApiException.class);
        assertThat(balance(source)).isEqualByComparingTo("75");
        assertThat(db.queryForObject("SELECT count(*) FROM account_operations WHERE transfer_id=?", Integer.class, transfer)).isEqualTo(1);
    }
    @Test void concurrentSameOperationDebitsOnlyOnce() throws Exception {
        UUID transfer = UUID.randomUUID();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Map<String, Object>> debit = () -> { start.await(); return operation(source, transfer, "DEBIT", "40"); };
            var first = pool.submit(debit); var second = pool.submit(debit); start.countDown();
            assertThat(first.get(20, TimeUnit.SECONDS)).isEqualTo(second.get(20, TimeUnit.SECONDS));
            assertThat(balance(source)).isEqualByComparingTo("60");
        }
    }
    @Test void creditAndRefundRaceHasExactlyOneWinner() throws Exception {
        UUID transfer = UUID.randomUUID();
        operation(source, transfer, "DEBIT", "40");
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var credit = pool.submit(() -> attempt(start, destination, transfer, "CREDIT"));
            var refund = pool.submit(() -> attempt(start, source, transfer, "REFUND"));
            start.countDown();
            assertThat(credit.get(20, TimeUnit.SECONDS) ^ refund.get(20, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(balance(source).add(balance(destination))).isEqualByComparingTo("100");
        assertThat(db.queryForObject("SELECT count(*) FROM account_operations WHERE transfer_id=? AND kind IN ('CREDIT','REFUND')",
            Integer.class, transfer)).isEqualTo(1);
    }
    boolean attempt(CountDownLatch start, UUID account, UUID transfer, String kind) throws InterruptedException {
        start.await();
        try { operation(account, transfer, kind, "40"); return true; }
        catch (ApiException ex) { assertThat(ex.status().value()).isEqualTo(409); return false; }
    }
    @Test void unmatchedRefundAndWrongOwnerDoNotMutateBalances() {
        assertThatThrownBy(() -> operation(source, UUID.randomUUID(), "REFUND", "10")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> tx.execute(s -> service.operate(source, UUID.randomUUID(), "DEBIT", BigDecimal.TEN, UUID.randomUUID())))
            .isInstanceOf(ApiException.class);
        assertThat(balance(source)).isEqualByComparingTo("100");
    }
    @Test void blockingAccountCannotPreventCompensationOfExistingDebit() {
        UUID transfer = UUID.randomUUID();
        operation(source, transfer, "DEBIT", "40");
        db.update("UPDATE accounts SET status='BLOCKED' WHERE id=?", source);
        assertThatThrownBy(() -> operation(source, UUID.randomUUID(), "DEBIT", "1")).isInstanceOf(ApiException.class);
        var refund = operation(source, transfer, "REFUND", "40");
        assertThat(operation(source, transfer, "REFUND", "40")).isEqualTo(refund);
        assertThat(balance(source)).isEqualByComparingTo("100");
    }
    @Test void creditRequiresMatchingDebitAmountInitiatorAndDifferentAccount() {
        UUID transfer = UUID.randomUUID();
        assertThatThrownBy(() -> operation(destination, transfer, "CREDIT", "40")).isInstanceOf(ApiException.class);
        operation(source, transfer, "DEBIT", "40");
        assertThatThrownBy(() -> operation(destination, transfer, "CREDIT", "41")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> operation(source, transfer, "CREDIT", "40")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> tx.execute(s -> service.operate(destination, transfer, "CREDIT",
            new BigDecimal("40"), UUID.randomUUID()))).isInstanceOf(ApiException.class);
        assertThat(balance(source)).isEqualByComparingTo("60");
        assertThat(balance(destination)).isEqualByComparingTo("0");
        operation(destination, transfer, "CREDIT", "40");
        assertThat(balance(destination)).isEqualByComparingTo("40");
        assertThatThrownBy(() -> operation(source, transfer, "REFUND", "40")).isInstanceOf(ApiException.class);
    }
    @Test void creditedTransferCannotFollowAnAlreadyCommittedRefund() {
        UUID transfer = UUID.randomUUID();
        operation(source, transfer, "DEBIT", "40");
        operation(source, transfer, "REFUND", "40");
        assertThatThrownBy(() -> operation(destination, transfer, "CREDIT", "40")).isInstanceOf(ApiException.class);
        assertThat(balance(source)).isEqualByComparingTo("100");
        assertThat(balance(destination)).isEqualByComparingTo("0");
    }
}
