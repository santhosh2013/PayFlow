package com.payflow.account;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Account and durable balance-operation service. */
@SpringBootApplication(scanBasePackages = {"com.payflow.account", "com.payflow.common"})
public class AccountApplication {
    public static void main(String[] args) { SpringApplication.run(AccountApplication.class, args); }
}
