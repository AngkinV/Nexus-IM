package com.nexus.chat.config;

import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Rejects Hibernate schema mutation before the EntityManagerFactory can run update DDL. */
@Configuration(proxyBeanMethods = false)
public class ChatParticipantJpaGuard {
    @Bean
    static BeanFactoryPostProcessor chatParticipantDdlGuard(Environment environment) {
        return beanFactory -> {
            if (!environment.getProperty("agent.chat-participant.enabled", Boolean.class, false)) return;
            for (String key : List.of("spring.jpa.hibernate.ddl-auto", "spring.jpa.properties.hibernate.hbm2ddl.auto")) {
                String action = environment.getProperty(key, "none").toLowerCase(Locale.ROOT);
                if (!Set.of("none", "validate").contains(action)) {
                    throw new IllegalStateException("M3 participant requires " + key + "=none or validate before JPA initialization");
                }
            }
            if (environment.getProperty("spring.jpa.generate-ddl", Boolean.class, false)
                    || !"none".equalsIgnoreCase(environment.getProperty(
                    "spring.jpa.properties.jakarta.persistence.schema-generation.database.action", "none"))) {
                throw new IllegalStateException("M3 participant requires JPA schema generation to be disabled before initialization");
            }
        };
    }
}
