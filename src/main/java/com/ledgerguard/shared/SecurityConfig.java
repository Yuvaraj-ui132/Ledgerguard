package com.ledgerguard.shared;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/**
 * Stateless zero-trust HMAC-SHA256 JWT security configuration with role-based access control.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            JwtTokenService jwtTokenService,
            Environment environment,
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver) throws Exception {
        JwtAuthenticationFilter jwtFilter = new JwtAuthenticationFilter(jwtTokenService);
        boolean allowDevAuth = !environment.acceptsProfiles(Profiles.of("prod"));

        return http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers(HttpMethod.GET,
                            "/",
                            "/index.html",
                            "/favicon.ico",
                            "/assets/**",
                            "/css/**",
                            "/js/**"
                    ).permitAll();
                    auth.requestMatchers(
                            "/actuator/health",
                            "/actuator/health/**",
                            "/actuator/info"
                    ).permitAll();
                    auth.requestMatchers(HttpMethod.GET,
                            "/actuator/metrics",
                            "/actuator/metrics/**",
                            "/actuator/prometheus"
                    ).hasAnyRole("ADMIN", "AUDITOR");
                    auth.requestMatchers(HttpMethod.GET,
                            "/v3/api-docs/**",
                            "/swagger-ui/**",
                            "/swagger-ui.html"
                    ).permitAll();
                    if (allowDevAuth) {
                        auth.requestMatchers(HttpMethod.POST, "/api/v1/dev/**").permitAll();
                    }
                    auth.requestMatchers(HttpMethod.POST,
                                    "/api/v1/accounts",
                                    "/api/v1/journals",
                                    "/api/v1/journals/*/reverse",
                                    "/api/v1/payments"
                            ).hasAnyRole("INGESTION", "ADMIN")
                            .requestMatchers(HttpMethod.POST,
                                    "/api/v1/reconciliation/batches/**",
                                    "/api/v1/triage/breaks/**",
                                    "/api/v1/approvals"
                            ).hasAnyRole("OPS_MAKER", "ADMIN")
                            .requestMatchers(HttpMethod.POST,
                                    "/api/v1/approvals/*/decision"
                            ).hasAnyRole("OPS_CHECKER", "ADMIN")
                            .requestMatchers(HttpMethod.GET,
                                    "/api/v1/accounts/**",
                                    "/api/v1/journals/**",
                                    "/api/v1/reconciliation/**"
                            ).hasAnyRole("OPS_MAKER", "OPS_CHECKER", "AUDITOR", "ADMIN", "INGESTION")
                            .requestMatchers(HttpMethod.GET,
                                    "/api/v1/approvals/**",
                                    "/api/v1/audit/**"
                            ).hasAnyRole("OPS_MAKER", "OPS_CHECKER", "AUDITOR", "ADMIN")
                            .requestMatchers("/api/v1/outbox/**").hasRole("ADMIN")
                            .anyRequest().authenticated();
                })
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, authException) ->
                                exceptionResolver.resolveException(request, response, null, authException))
                        .accessDeniedHandler((request, response, accessDeniedException) ->
                                exceptionResolver.resolveException(request, response, null, accessDeniedException))
                )
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
