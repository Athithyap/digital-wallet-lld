package com.example.wallet.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * Turns on @Async. With spring.threads.virtual.enabled=true, Spring Boot's default
 * "applicationTaskExecutor" runs each @Async call on its own virtual thread.
 */
@Configuration
@EnableAsync
public class AsyncConfig {
}
