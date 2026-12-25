package com.payflow.notification;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.payflow.common.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.*;
import org.springframework.retry.annotation.Backoff;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/** Database uniqueness is the consumer's inbox, independent of Kafka delivery count. */
@RestController
public class Notifications {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    public Notifications(JdbcTemplate db, ObjectMapper json) { this.db = db; this.json = json; }
    public record Completed(UUID eventId, UUID transferId, UUID customerId, UUID sourceAccountId,
                            UUID destinationAccountId, BigDecimal amount, String status, Instant occurredAt) {}
    @RetryableTopic(attempts = "4", backoff = @Backoff(delay = 1000, multiplier = 2),
        autoCreateTopics = "true", numPartitions = "3", replicationFactor = "1")
    @KafkaListener(topics = "payflow.transfer.completed", groupId = "payflow-notifications")
    @Transactional
    public void consume(String payload) throws JsonProcessingException {
        Completed event = json.readValue(payload, Completed.class);
        if (event.eventId() == null || event.transferId() == null || event.customerId() == null
                || event.occurredAt() == null || event.sourceAccountId() == null
                || event.destinationAccountId() == null || !"COMPLETED".equals(event.status())) {
            throw new IllegalArgumentException("Invalid completed-transfer event");
        }
        Domain.money(event.amount());
        // Simulation completes atomically with persistence. A real email provider needs a separate delivery outbox.
        db.update("""
            INSERT INTO notifications(id,event_id,transfer_id,customer_id,status,attempts,message,delivered_at)
            VALUES (?,?,?,?,'DELIVERED',1,?,now()) ON CONFLICT(event_id) DO NOTHING
            """, UUID.randomUUID(), event.eventId(), event.transferId(), event.customerId(),
            "Transfer " + event.transferId() + " completed");
    }
    @DltHandler
    public void deadLetter(ConsumerRecord<String, String> record) {
        db.update("""
            INSERT INTO notification_dead_letters(id,topic,partition_id,offset_id,status)
            VALUES (?,?,?,?,'REQUIRES_REVIEW') ON CONFLICT(topic,partition_id,offset_id) DO NOTHING
            """, UUID.randomUUID(), record.topic(), record.partition(), record.offset());
    }
    @GetMapping("/api/notifications")
    public Map<String, Object> list(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return Domain.page(db.queryForList("""
            SELECT id,transfer_id AS "transferId",status,message,created_at AS "createdAt"
            FROM notifications WHERE customer_id=? ORDER BY created_at DESC,id LIMIT ? OFFSET ?
            """, Domain.user(jwt), Domain.size(size), Domain.offset(page, size)), page, size);
    }
}
