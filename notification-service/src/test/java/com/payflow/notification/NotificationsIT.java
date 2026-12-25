package com.payflow.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import static org.assertj.core.api.Assertions.*;

/** Database-backed inbox tests independent of broker delivery guarantees. */
class NotificationsIT {
    static PostgreSQLContainer<?> postgres;
    static JdbcTemplate db;
    static TransactionTemplate tx;
    static String schema;
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    Notifications notifications;

    @BeforeAll static void database() {
        String url = System.getenv("PAYFLOW_TEST_DB_URL");
        String user = System.getenv("PAYFLOW_TEST_DB_USER"), password = System.getenv("PAYFLOW_TEST_DB_PASSWORD");
        if (url == null || url.isBlank()) {
            postgres = new PostgreSQLContainer<>("postgres:17-alpine");
            postgres.start(); url = postgres.getJdbcUrl(); user = postgres.getUsername(); password = postgres.getPassword();
        }
        schema = "test_notification_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(new DriverManagerDataSource(url, user, password)).execute("CREATE SCHEMA " + schema);
        var dataSource = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, user, password);
        db = new JdbcTemplate(dataSource); tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        Flyway.configure().dataSource(dataSource).defaultSchema(schema).locations("classpath:db/migration").load().migrate();
    }
    @AfterAll static void close() {
        if (db != null) db.execute("DROP SCHEMA " + schema + " CASCADE");
        if (postgres != null) postgres.stop();
    }
    @BeforeEach void create() { notifications = new Notifications(db, json); }
    String payload(UUID eventId, String status) throws Exception {
        return json.writeValueAsString(new Notifications.Completed(eventId, UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), UUID.randomUUID(), BigDecimal.TEN, status, Instant.now()));
    }
    void consume(String payload) {
        tx.executeWithoutResult(s -> {
            try { notifications.consume(payload); }
            catch (com.fasterxml.jackson.core.JsonProcessingException ex) { throw new IllegalArgumentException(ex); }
        });
    }
    @Test void duplicateConcurrentDeliveryProducesOneDeliveredNotification() throws Exception {
        UUID id = UUID.randomUUID(); String payload = payload(id, "COMPLETED");
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Void> delivery = () -> { start.await(); consume(payload); return null; };
            var first = pool.submit(delivery); var second = pool.submit(delivery); start.countDown();
            first.get(20, TimeUnit.SECONDS); second.get(20, TimeUnit.SECONDS);
        }
        consume(payload);
        var rows = db.queryForList("SELECT status,attempts,delivered_at FROM notifications WHERE event_id=?", id);
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst()).containsEntry("status", "DELIVERED").containsEntry("attempts", 1);
        assertThat(rows.getFirst().get("delivered_at")).isNotNull();
    }
    @Test void invalidCompletionCannotCreateNotification() throws Exception {
        UUID id = UUID.randomUUID();
        String invalid = payload(id, "FAILED");
        assertThatThrownBy(() -> consume(invalid)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> consume("{\"status\":\"COMPLETED\"}")).isInstanceOf(IllegalArgumentException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM notifications WHERE event_id=?", Integer.class, id)).isZero();
    }
    @Test void deadLetterReplayIsDeduplicatedByBrokerCoordinates() {
        var record = new ConsumerRecord<String, String>("payflow.transfer.completed-dlt", 1, 7L, "key", "invalid");
        notifications.deadLetter(record); notifications.deadLetter(record);
        assertThat(db.queryForObject("SELECT count(*) FROM notification_dead_letters WHERE topic=? AND partition_id=1 AND offset_id=7",
            Integer.class, record.topic())).isEqualTo(1);
    }
}
