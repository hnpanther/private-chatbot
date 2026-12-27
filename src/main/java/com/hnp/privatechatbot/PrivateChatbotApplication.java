package com.hnp.privatechatbot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Entry point for the Private Chatbot application.
 *
 * Tech stack: Spring Boot 4.2.0, Spring AI 2.1.0, Spring Security 7,
 * PostgreSQL + pgVector, Thymeleaf, OpenAI-compatible LLM backends, Ollama.
 */
@SpringBootApplication
@EnableScheduling
public class PrivateChatbotApplication {

    public static void main(String[] args) {
        // Dates are stored without a zone, so the process must use the same one as the Clock bean on every machine.
        String zone = System.getenv("APP_TIME_ZONE");
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(
                java.time.ZoneId.of(zone == null || zone.isBlank() ? "Asia/Tehran" : zone.strip())));
        SpringApplication.run(PrivateChatbotApplication.class, args);
    }
}
