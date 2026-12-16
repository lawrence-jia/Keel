package com.conductor;

import com.conductor.memory.DefaultMemoryEngine;
import com.conductor.memory.MemoryStore;
import com.conductor.sdk.MemoryContextEngine;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@EnableScheduling
@SpringBootApplication
public class ConductorApplication {
    public static void main(String[] args) {
        SpringApplication.run(ConductorApplication.class, args);
    }

    @Bean
    @ConditionalOnMissingBean(IdentityProvider.class)
    IdentityProvider identityProvider(JdbcTemplate db, @Value("${conductor.admin-token:}") String token) {
        return new LocalDirectory(db, token);
    }

    @Bean
    @ConditionalOnMissingBean(MemoryContextEngine.class)
    MemoryContextEngine memoryEngine(MemoryStore store) {
        return new DefaultMemoryEngine(store);
    }

    @Bean(destroyMethod = "shutdown")
    ExecutorService conductorExecutor() {
        return new ThreadPoolExecutor(8, 32, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(128));
    }
}
