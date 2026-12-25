package com.payflow.transfer;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Persistent saga and transactional event publisher. */
@EnableScheduling
@SpringBootApplication(scanBasePackages = {"com.payflow.transfer", "com.payflow.common"})
public class TransferApplication {
    public static void main(String[] args) { SpringApplication.run(TransferApplication.class, args); }
}
