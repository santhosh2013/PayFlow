package com.payflow.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.common.ApiException;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.PostgreSQLContainer;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Drives the real saga against PostgreSQL and actual downstream HTTP responses. */
class TransferServiceIT {
    static PostgreSQLContainer<?> postgres;
    static JdbcTemplate db;
    static TransactionTemplate tx;
    static String schema;
    HttpServer server;
    TransferService service;
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    UUID owner, source, destination;
    int debitStatus, creditStatus, ledgerStatus;
    boolean lostCreditResponse;
    BigDecimal available;
    List<String> calls;
    Set<UUID> credited;
    AtomicInteger creditEffects;

    @BeforeAll static void database() {
        String url = System.getenv("PAYFLOW_TEST_DB_URL");
        String user = System.getenv("PAYFLOW_TEST_DB_USER"), password = System.getenv("PAYFLOW_TEST_DB_PASSWORD");
        if (url == null || url.isBlank()) {
            postgres = new PostgreSQLContainer<>("postgres:17-alpine");
            postgres.start(); url = postgres.getJdbcUrl(); user = postgres.getUsername(); password = postgres.getPassword();
        }
        schema = "test_transfer_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(new DriverManagerDataSource(url, user, password)).execute("CREATE SCHEMA " + schema);
        var dataSource = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, user, password);
        db = new JdbcTemplate(dataSource); tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        Flyway.configure().dataSource(dataSource).defaultSchema(schema).locations("classpath:db/migration").load().migrate();
    }
    @AfterAll static void closeDatabase() {
        if (db != null) db.execute("DROP SCHEMA " + schema + " CASCADE");
        if (postgres != null) postgres.stop();
    }
    @BeforeEach void downstream() throws Exception {
        db.execute("TRUNCATE outbox_events,transfer_history,saga_states,idempotency_records,transfers");
        owner = UUID.randomUUID(); source = UUID.randomUUID(); destination = UUID.randomUUID();
        debitStatus = creditStatus = ledgerStatus = 200; available = new BigDecimal("100");
        calls = new CopyOnWriteArrayList<>(); credited = ConcurrentHashMap.newKeySet(); creditEffects = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            int status = 200;
            String body = "{}";
            if (exchange.getRequestMethod().equals("GET")) {
                UUID id = UUID.fromString(path.substring(path.lastIndexOf('/') + 1));
                body = json.writeValueAsString(new TransferService.Account(id, owner, "PFTEST", "test", "USD", "ACTIVE", available, available));
            } else if (path.endsWith("/operations")) {
                var request = json.readTree(exchange.getRequestBody());
                String kind = request.get("kind").asText(); calls.add(kind);
                status = switch (kind) { case "DEBIT" -> debitStatus; case "CREDIT" -> creditStatus; default -> 200; };
                if (kind.equals("CREDIT") && status == 200) {
                    if (credited.add(UUID.fromString(request.get("transferId").asText()))) creditEffects.incrementAndGet();
                    if (lostCreditResponse) { exchange.close(); return; }
                }
            } else { calls.add("LEDGER"); status = ledgerStatus; }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        service = new TransferService(db, tx, RestClient.create(), json, new SimpleMeterRegistry(), base, base);
    }
    @AfterEach void stopServer() { if (server != null) server.stop(0); }
    TransferService.Transfer initiate(String key) {
        return service.initiate(owner, key, new TransferService.Payment(source, destination, new BigDecimal("25")));
    }
    void step(UUID id) {
        db.update("UPDATE saga_states SET next_attempt_at=now() WHERE transfer_id=?", id);
        tx.executeWithoutResult(s -> service.advance(id));
    }
    String state(UUID id) { return service.get(id).status(); }

    @Test void successfulSagaPersistsEveryStateAndExactlyOneOutboxEvent() {
        UUID id = initiate("success").id();
        assertThat(state(id)).isEqualTo("PENDING");
        step(id); assertThat(state(id)).isEqualTo("DEBITED");
        step(id); assertThat(state(id)).isEqualTo("CREDITED");
        step(id); assertThat(state(id)).isEqualTo("COMPLETED");
        step(id);
        assertThat(calls).containsExactly("DEBIT", "CREDIT", "LEDGER");
        assertThat(db.queryForList("SELECT state FROM transfer_history WHERE transfer_id=?", String.class, id))
            .containsExactlyInAnyOrder("PENDING", "DEBITED", "CREDITED", "COMPLETED");
        assertThat(db.queryForObject("SELECT count(*) FROM outbox_events WHERE transfer_id=?", Integer.class, id)).isEqualTo(1);
    }
    @Test void insufficientBalanceCreatesNoTransfer() {
        available = BigDecimal.ONE;
        assertThatThrownBy(() -> initiate("poor")).isInstanceOfSatisfying(ApiException.class,
            ex -> assertThat(ex.status().value()).isEqualTo(422));
        assertThat(db.queryForObject("SELECT count(*) FROM transfers", Integer.class)).isZero();
    }
    @Test void authoritativeDebitFailureNeverCreditsOrRefunds() {
        UUID id = initiate("debit-reject").id(); debitStatus = 422;
        step(id); step(id);
        assertThat(state(id)).isEqualTo("FAILED"); assertThat(calls).containsExactly("DEBIT");
    }
    @Test void definitiveCreditFailureCompensatesDebit() {
        UUID id = initiate("compensate").id(); creditStatus = 409;
        step(id); step(id); assertThat(state(id)).isEqualTo("COMPENSATING");
        step(id); assertThat(state(id)).isEqualTo("FAILED");
        assertThat(calls).containsExactly("DEBIT", "CREDIT", "REFUND");
        assertThat(db.queryForObject("SELECT count(*) FROM outbox_events", Integer.class)).isZero();
    }
    @Test void lostCreditAcknowledgmentRetriesForwardAndNeverRefunds() {
        UUID id = initiate("uncertain").id(); step(id); lostCreditResponse = true;
        step(id);
        assertThat(state(id)).isEqualTo("DEBITED");
        assertThat(db.queryForObject("SELECT attempts FROM saga_states WHERE transfer_id=?", Integer.class, id)).isEqualTo(1);
        assertThat(db.queryForObject("SELECT next_attempt_at>now() FROM saga_states WHERE transfer_id=?", Boolean.class, id)).isTrue();
        lostCreditResponse = false; step(id); step(id);
        assertThat(state(id)).isEqualTo("COMPLETED");
        assertThat(creditEffects.get()).isEqualTo(1); assertThat(calls).doesNotContain("REFUND");
    }
    @Test void creditServerFailureIsUncertainRatherThanCompensated() {
        UUID id = initiate("credit-503").id(); step(id); creditStatus = 503; step(id);
        assertThat(state(id)).isEqualTo("DEBITED"); assertThat(calls).doesNotContain("REFUND");
        creditStatus = 200; step(id); step(id); assertThat(state(id)).isEqualTo("COMPLETED");
    }
    @Test void ledgerFailureAfterCreditRecoversForwardOnly() {
        UUID id = initiate("ledger-failure").id(); step(id); step(id); ledgerStatus = 422; step(id);
        assertThat(state(id)).isEqualTo("CREDITED"); assertThat(calls).doesNotContain("REFUND");
        ledgerStatus = 200; step(id);
        assertThat(state(id)).isEqualTo("COMPLETED");
        assertThat(calls).containsExactly("DEBIT", "CREDIT", "LEDGER", "LEDGER");
    }
    @Test void sameKeyReplaysDifferentKeyCreatesNewTransferAndChangedPayloadConflicts() throws Exception {
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<UUID> request = () -> { gate.await(); return initiate("same-key").id(); };
            var first = pool.submit(request); var second = pool.submit(request); gate.countDown();
            UUID id = first.get(20, TimeUnit.SECONDS);
            assertThat(second.get(20, TimeUnit.SECONDS)).isEqualTo(id);
            assertThat(initiate("different-key").id()).isNotEqualTo(id);
        }
        assertThatThrownBy(() -> service.initiate(owner, "same-key",
            new TransferService.Payment(source, destination, BigDecimal.TEN))).isInstanceOfSatisfying(ApiException.class,
                ex -> assertThat(ex.status().value()).isEqualTo(409));
        assertThat(db.queryForObject("SELECT count(*) FROM transfers", Integer.class)).isEqualTo(2);
    }
    @Test @SuppressWarnings("unchecked")
    void outboxKeepsUnpublishedRowOnBrokerFailureAndRetriesSameEvent() {
        UUID id = initiate("outbox").id(); step(id); step(id); step(id);
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("broker offline")));
        var workers = new TransferWorkers(service, db, tx, kafka, new SimpleMeterRegistry());
        workers.publish();
        assertThat(db.queryForObject("SELECT published_at IS NULL FROM outbox_events", Boolean.class)).isTrue();
        assertThat(db.queryForObject("SELECT attempts FROM outbox_events", Integer.class)).isEqualTo(1);
        workers.publish(); verify(kafka, times(1)).send(anyString(), anyString(), anyString());
        db.update("UPDATE outbox_events SET next_attempt_at=now()");
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(CompletableFuture.completedFuture(null));
        workers.publish();
        assertThat(db.queryForObject("SELECT published_at IS NOT NULL FROM outbox_events", Boolean.class)).isTrue();
        assertThat(db.queryForObject("SELECT attempts FROM outbox_events", Integer.class)).isEqualTo(2);
        workers.publish(); verify(kafka, times(2)).send(anyString(), eq(source.toString()), anyString());
    }
}
