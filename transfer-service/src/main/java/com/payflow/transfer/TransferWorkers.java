package com.payflow.transfer;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.kafka.KafkaException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.slf4j.LoggerFactory;

/** Broker acknowledgment precedes publication marking; duplicates are expected after crashes. */
@Component
public class TransferWorkers {
    private final TransferService service;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final KafkaTemplate<String, String> kafka;
    private final MeterRegistry metrics;
    private boolean outboxEnabled = true;
    public TransferWorkers(TransferService service, JdbcTemplate db, TransactionTemplate tx,
            KafkaTemplate<String, String> kafka, MeterRegistry metrics) {
        this.service = service; this.db = db; this.tx = tx; this.kafka = kafka; this.metrics = metrics;
    }
    @Autowired
    void configureOutbox(@Value("${payflow.outbox.enabled:true}") boolean enabled) {
        outboxEnabled = enabled;
        if (!enabled) LoggerFactory.getLogger(TransferWorkers.class)
            .warn("Kafka publication is explicitly disabled; completion events remain in the durable outbox");
    }
    @Scheduled(fixedDelayString = "${payflow.saga-delay-ms:500}")
    public void sagas() { service.recover(); }

    @Scheduled(fixedDelayString = "${payflow.outbox-delay-ms:1000}")
    public void publish() {
        if (!outboxEnabled) return;
        tx.executeWithoutResult(status -> {
            var rows = db.queryForList("""
                SELECT * FROM outbox_events WHERE published_at IS NULL AND next_attempt_at<=now()
                ORDER BY created_at LIMIT 20 FOR UPDATE SKIP LOCKED
                """);
            for (var row : rows) {
                try {
                    kafka.send("payflow.transfer.completed", row.get("event_key").toString(), row.get("payload").toString())
                        .get(5, TimeUnit.SECONDS);
                    db.update("UPDATE outbox_events SET published_at=now(),attempts=attempts+1 WHERE id=?", row.get("id"));
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Outbox publication interrupted", ex);
                } catch (ExecutionException | TimeoutException | KafkaException | org.apache.kafka.common.KafkaException ex) {
                    db.update("""
                        UPDATE outbox_events SET attempts=attempts+1,next_attempt_at=now()+interval '5 seconds'
                        WHERE id=?
                        """, row.get("id"));
                    metrics.counter("payflow.outbox.failures").increment();
                }
            }
        });
    }
}
