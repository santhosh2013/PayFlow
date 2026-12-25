package com.payflow.transfer;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Broker boundary failures must schedule durable retries, never claim publication. */
class TransferWorkersTest {
    JdbcTemplate db;
    KafkaTemplate<String, String> kafka;
    SimpleMeterRegistry metrics;
    TransferWorkers workers;
    UUID event;
    @BeforeEach @SuppressWarnings("unchecked")
    void setup() {
        db = mock(JdbcTemplate.class); kafka = mock(KafkaTemplate.class);
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        metrics = new SimpleMeterRegistry(); event = UUID.randomUUID();
        when(db.queryForList(anyString())).thenReturn(List.of(Map.of("id", event, "event_key", "source", "payload", "{\"status\":\"COMPLETED\"}")));
        workers = new TransferWorkers(mock(TransferService.class), db, new TransactionTemplate(manager), kafka, metrics);
    }
    @Test void asynchronousBrokerFailureSchedulesRetryAndDoesNotMarkPublished() {
        when(kafka.send(anyString(), anyString(), anyString()))
            .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("unavailable")));
        workers.publish();
        verify(db).update(contains("next_attempt_at=now()+interval '5 seconds'"), eq(event));
        verify(db, never()).update(contains("published_at=now()"), eq(event));
        assertThat(metrics.counter("payflow.outbox.failures").count()).isEqualTo(1);
    }
    @Test void synchronousKafkaFailureAlsoSchedulesRetry() {
        when(kafka.send(anyString(), anyString(), anyString())).thenThrow(new KafkaException("broker metadata unavailable"));
        workers.publish();
        verify(db).update(contains("next_attempt_at=now()+interval '5 seconds'"), eq(event));
        verify(db, never()).update(contains("published_at=now()"), eq(event));
    }
    @Test void acknowledgedEventIsPublishedWithStablePartitionKey() {
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(CompletableFuture.completedFuture(null));
        workers.publish();
        verify(kafka).send("payflow.transfer.completed", "source", "{\"status\":\"COMPLETED\"}");
        verify(db).update(contains("published_at=now()"), eq(event));
        verify(db, never()).update(contains("next_attempt_at=now()+interval"), eq(event));
    }
    @Test void explicitLocalPauseLeavesOutboxUntouched() {
        workers.configureOutbox(false);
        workers.publish();
        verifyNoInteractions(kafka);
        verify(db, never()).queryForList(anyString());
        verify(db, never()).update(anyString(), any(Object[].class));
    }
    @Test void publicationCanBeReenabledWithoutChangingEventIdentity() {
        workers.configureOutbox(false);
        workers.publish();
        workers.configureOutbox(true);
        when(kafka.send(anyString(), anyString(), anyString())).thenReturn(CompletableFuture.completedFuture(null));
        workers.publish();
        verify(kafka).send("payflow.transfer.completed", "source", "{\"status\":\"COMPLETED\"}");
        verify(db).update(contains("published_at=now()"), eq(event));
    }
}
