package com.payflow.notification;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Duplicate-safe simulated notification delivery. */
@SpringBootApplication(scanBasePackages = {"com.payflow.notification", "com.payflow.common"})
public class NotificationApplication {
    public static void main(String[] args) { SpringApplication.run(NotificationApplication.class, args); }
}
