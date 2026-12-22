package com.nexus.chat.config;

import com.nexus.chat.security.JwtAuthenticationFilter;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;

@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final AllowedOrigins allowedOrigins;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            .cors(cors -> cors.configurationSource(corsConfigurationSource()))
            .csrf(csrf -> csrf.disable())
            .headers(headers -> headers.frameOptions(frame -> frame.disable()))
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(org.springframework.http.HttpMethod.POST, "/api/terminal-connector/connect", "/api/terminal-connector/exchange", "/api/terminal-connector/claim").permitAll() // Dedicated per-host credentials checked by TerminalAgentService on every request.
                .requestMatchers("/api/auth/**", "/ws/**", "/ws-native/**", "/error").permitAll()
                .requestMatchers("/api/files/preview/**", "/api/files/download/**").permitAll()
                .requestMatchers("/uploads/**").permitAll() // 静态上传文件访问
                .requestMatchers("/models/**", "/motions/**").permitAll() // 3D assets
                .requestMatchers("/apk/**").permitAll() // APK 下载
                .requestMatchers("/api/app/**").permitAll() // 版本检查
                .requestMatchers("/internal/funnel/readiness").permitAll() // Funnel profile supplies a loopback-only safety probe; gateway blocks this path.
                .requestMatchers("/internal/agent/**").permitAll() // Python Agent <-> Java internal API（Bearer token 校验：publish 在控制器内，MCP 在 AgentInternalTokenFilter）
                .requestMatchers("/api/local-agent-discovery/**").authenticated()
                .anyRequest().authenticated()
            )
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();

        configuration.setAllowedOriginPatterns(allowedOrigins.patterns());
        configuration.setAllowedMethods(Arrays.asList("GET", "HEAD", "POST", "PUT", "DELETE", "OPTIONS", "PATCH"));
        configuration.setAllowedHeaders(Arrays.asList("Authorization", "Content-Type", "X-Requested-With", "Accept", "Origin", "Sec-WebSocket-Extensions", "Sec-WebSocket-Key", "Sec-WebSocket-Version"));
        configuration.setAllowCredentials(true);
        configuration.setExposedHeaders(Arrays.asList("Authorization", "X-Tavern-Generation"));
        configuration.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        // Exact native origin only on the local namespace; this is NOT authorization or a proxy bypass.
        CorsConfiguration localDiscovery = new CorsConfiguration();
        localDiscovery.setAllowedOrigins(java.util.List.of("nexus-local-agent://device"));
        localDiscovery.setAllowedMethods(java.util.List.of("GET", "POST"));
        localDiscovery.setAllowedHeaders(java.util.List.of("Authorization", "Content-Type", "Origin",
                "X-Nexus-Local-Instance", "X-Nexus-Local-Device", "X-Nexus-Local-Timestamp",
                "X-Nexus-Local-Nonce", "X-Nexus-Local-Proof"));
        localDiscovery.setAllowCredentials(false);
        source.registerCorsConfiguration("/api/local-agent-discovery/**", localDiscovery);
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

}
