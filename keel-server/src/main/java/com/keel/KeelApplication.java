package com.keel;

import com.keel.memory.DefaultMemoryEngine;
import com.keel.memory.MemoryStore;
import com.keel.api.MemoryContextEngine;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@EnableScheduling
@SpringBootApplication
public class KeelApplication {
    public static void main(String[] args) {
        SpringApplication.run(KeelApplication.class, args);
    }

    @Bean
    @ConditionalOnMissingBean(MemoryContextEngine.class)
    MemoryContextEngine memoryEngine(MemoryStore store) {
        return new DefaultMemoryEngine(store);
    }

    @Bean(destroyMethod = "shutdown")
    ThreadPoolExecutor keelExecutor(@Value("${keel.pool.core:8}") int core,
                                    @Value("${keel.pool.max:32}") int max,
                                    @Value("${keel.pool.queue:128}") int queue) {
        if (core < 1) throw new IllegalArgumentException("至少需要一个核心线程");
        var pool = new ThreadPoolExecutor(core, max, 60, TimeUnit.SECONDS, new LinkedBlockingQueue<>(queue));
        pool.prestartAllCoreThreads();
        return pool;
    }
}
