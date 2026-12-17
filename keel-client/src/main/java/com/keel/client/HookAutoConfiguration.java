package com.keel.client;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.io.File;
import java.io.IOException;

@AutoConfiguration
public class HookAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    KeelHooks keelHooks(Environment env, ObjectProvider<Hook<?>> hooks) {
        return new KeelHooks(env.getProperty("keel.hooks.agent-id", ""), hooks.stream().toList());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty("keel.hooks.port")
    @ConditionalOnMissingBean
    HookService hookService(KeelHooks hooks, Environment env) throws IOException {
        return new HookService(hooks, env.getRequiredProperty("keel.hooks.port", Integer.class),
                env.getRequiredProperty("keel.hooks.version"), env.getRequiredProperty("keel.hooks.token"),
                env.getProperty("keel.hooks.cert", File.class), env.getProperty("keel.hooks.key", File.class));
    }
}
