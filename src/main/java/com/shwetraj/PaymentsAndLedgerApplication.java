package com.shwetraj;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * Main application class for the Payments and Ledger Engine.
 *
 * Entry point for the payment orchestration, ledger, billing, and reconciliation monolith.
 *
 * @author Shwet Raj
 * @version 1.0.0
 */
@SpringBootApplication(scanBasePackages = "com.shwetraj")
@EntityScan(basePackages = "com.shwetraj")
@EnableTransactionManagement(order = 100)
@EnableScheduling
@EnableAsync
@EnableCaching
@Slf4j
public class PaymentsAndLedgerApplication {

    public static void main(String[] args) {
        SpringApplication.run(PaymentsAndLedgerApplication.class, args);

        // Use SLF4J so the startup banner respects the configured log level,
        // log format (JSON/structured), and any log-aggregation pipeline.
        String sep = "=".repeat(70);
        log.info(sep);
        log.info("Payments and Ledger Engine started successfully!");
        log.info("Developed by: Shwet Raj");
        log.info(sep);
        log.info("Swagger UI : http://localhost:8080/swagger-ui.html");
        log.info("Health     : http://localhost:8080/actuator/health");
        log.info(sep);
        log.info("Payment orchestration, ledger, billing, and reconciliation services are ready.");
        log.info(sep);
    }
}
