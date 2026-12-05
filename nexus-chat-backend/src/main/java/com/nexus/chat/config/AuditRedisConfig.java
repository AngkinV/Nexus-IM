package com.nexus.chat.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

/** Boot backs off when the memory factory exists. Audit explicitly separates
 * the primary cache/relay DB0 from memory DB2 on the same isolated endpoint. */
@Configuration
@Profile("audit")
public class AuditRedisConfig {
    @Bean
    @Primary
    public LettuceConnectionFactory connectionFactory(
            @Value("${spring.data.redis.host}") String host,
            @Value("${spring.data.redis.port}") int port,
            @Value("${spring.data.redis.username:}") String username,
            @Value("${spring.data.redis.password:}") String password) {
        if (!"127.0.0.1".equals(host) || port == 6379 || port < 1024 || port > 65535)
            throw new IllegalStateException("Audit requires an isolated loopback Redis endpoint");
        var config = new RedisStandaloneConfiguration(host, port);
        config.setDatabase(0);
        if (!username.isBlank()) config.setUsername(username);
        if (!password.isBlank()) config.setPassword(RedisPassword.of(password));
        return new LettuceConnectionFactory(config);
    }
}
