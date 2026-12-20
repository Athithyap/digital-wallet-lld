package com.example.wallet;

import org.springframework.boot.SpringApplication;

/**
 * Runs the app locally against a Testcontainers Postgres (no docker-compose needed):
 *   SPRING_PROFILES_ACTIVE=dev WALLET_SEED_PIN=... WALLET_JWT_SECRET=... ./mvnw spring-boot:test-run
 */
public class TestWalletApplication {

    public static void main(String[] args) {
        SpringApplication.from(WalletApplication::main)
                .with(TestcontainersConfiguration.class)
                .run(args);
    }
}
