package com.keel;

import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

import java.util.concurrent.ThreadPoolExecutor;

@EnableScheduling
@EnableConfigurationProperties(RunLimits.class)
@SpringBootApplication
public class KeelApplication {
    public static void main(String[] args) {
        SpringApplication.run(KeelApplication.class, args);
    }

    @Bean(destroyMethod = "shutdown")
    ThreadPoolExecutor keelExecutor(@Value("${keel.pool.core}") int core,
                                    @Value("${keel.pool.max}") int max,
                                    @Value("${keel.pool.queue}") int queue) {
        if (core < 1 || core > max || queue < 1)
            throw new IllegalArgumentException("运行线程池要求 1 ≤ KEEL_POOL_CORE ≤ KEEL_POOL_MAX，KEEL_POOL_QUEUE ≥ 1");
        return RunQueue.createExecutor(core,max,queue);
    }
}
