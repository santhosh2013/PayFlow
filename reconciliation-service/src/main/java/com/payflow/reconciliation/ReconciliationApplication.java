package com.payflow.reconciliation;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Persisted cross-service reconciliation reports and recovery triggers. */
@EnableScheduling
@SpringBootApplication(scanBasePackages = {"com.payflow.reconciliation", "com.payflow.common"})
public class ReconciliationApplication {
    public static void main(String[] args) { SpringApplication.run(ReconciliationApplication.class, args); }
}
