package com.payflow.notification;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.common.KafkaException;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.stereotype.Component;

/** A consumer is not ready when it cannot reach its durable input broker. */
@Component("kafka")
public class BrokerHealth implements HealthIndicator {
    private final KafkaAdmin admin;
    public BrokerHealth(KafkaAdmin admin) { this.admin = admin; }

    @Override public Health health() {
        AdminClient client = AdminClient.create(admin.getConfigurationProperties());
        try {
            client.describeCluster().nodes().get(2, TimeUnit.SECONDS);
            return Health.up().build();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Health.down().withDetail("reason", "Broker health interrupted").build();
        } catch (ExecutionException | TimeoutException | KafkaException ex) {
            return Health.down().withDetail("reason", "Broker unavailable").build();
        } finally { client.close(Duration.ofSeconds(1)); }
    }
}
