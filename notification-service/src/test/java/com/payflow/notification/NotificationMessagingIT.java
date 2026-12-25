package com.payflow.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Docker-required broker delivery tests; no external-infrastructure fallback or silent skipping. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext
class NotificationMessagingIT {
    static final String TOPIC = "payflow.transfer.completed";
    static final Duration DEADLINE = Duration.ofSeconds(45);
    static final String JWT_SECRET = randomSecret();
    static final String INTERNAL_SECRET = randomSecret();
    @Container static final PostgreSQLContainer<?> POSTGRES =
        new PostgreSQLContainer<>("postgres:17-alpine").withPassword(randomSecret());
    @Container static final KafkaContainer KAFKA =
        new KafkaContainer(DockerImageName.parse("apache/kafka:3.9.1"));
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired KafkaTemplate<String, String> producer;
    @Autowired KafkaListenerEndpointRegistry listeners;

    @DynamicPropertySource static void properties(DynamicPropertyRegistry properties) {
        properties.add("DB_URL", POSTGRES::getJdbcUrl);
        properties.add("DB_USER", POSTGRES::getUsername);
        properties.add("DB_PASSWORD", POSTGRES::getPassword);
        properties.add("KAFKA_BOOTSTRAP_SERVERS", KAFKA::getBootstrapServers);
        properties.add("JWT_SECRET", () -> JWT_SECRET);
        properties.add("INTERNAL_API_KEY", () -> INTERNAL_SECRET);
        properties.add("spring.kafka.listener.poll-timeout", () -> "100ms");
    }
    static String randomSecret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
    Notifications.Completed event() {
        return new Notifications.Completed(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("19.99"), "COMPLETED", Instant.now());
    }
    void send(Notifications.Completed event) throws Exception {
        // One partition makes the marker prove that all preceding duplicate records were consumed.
        producer.send(TOPIC, 0, "delivery-test", json.writeValueAsString(event)).get(20, TimeUnit.SECONDS);
    }
    int count(UUID id) {
        return db.queryForObject("SELECT count(*) FROM notifications WHERE event_id=?", Integer.class, id);
    }
    void deliveredOnce(Notifications.Completed event) {
        var rows = db.queryForList("SELECT status,attempts,delivered_at FROM notifications WHERE event_id=?", event.eventId());
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst()).containsEntry("status", "DELIVERED").containsEntry("attempts", 1);
        assertThat(rows.getFirst().get("delivered_at")).isNotNull();
    }
    MessageListenerContainer mainConsumer() {
        var consumer = listeners.getListenerContainers().stream()
            .filter(container -> "payflow-notifications".equals(container.getGroupId()))
            .findFirst().orElseThrow();
        await().atMost(DEADLINE).until(() -> consumer.getAssignedPartitions() != null
            && !consumer.getAssignedPartitions().isEmpty());
        return consumer;
    }
    @Test void duplicateKafkaRecordsProduceOneDeliveredDatabaseRow() throws Exception {
        mainConsumer();
        var completed = event(); var marker = event();
        send(completed); send(completed); send(marker);
        await().atMost(DEADLINE).untilAsserted(() -> assertThat(count(marker.eventId())).isEqualTo(1));
        deliveredOnce(completed);
        assertThat(db.queryForObject("SELECT count(*) FROM notification_dead_letters", Integer.class)).isZero();
    }
    @Test void pausedConsumerRetainsMessagesAndResumesWithoutDuplicateDelivery() throws Exception {
        var consumer = mainConsumer();
        var completed = event(); var marker = event();
        consumer.pause();
        try {
            await().atMost(DEADLINE).until(consumer::isContainerPaused);
            send(completed); send(completed); send(marker);
            await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(3))
                .untilAsserted(() -> assertThat(count(completed.eventId())).isZero());
        } finally {
            consumer.resume();
        }
        await().atMost(DEADLINE).untilAsserted(() -> assertThat(count(marker.eventId())).isEqualTo(1));
        deliveredOnce(completed);
        assertThat(consumer.isContainerPaused()).isFalse();
    }
}
