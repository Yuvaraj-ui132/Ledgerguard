package com.ledgerguard.shared;

import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.servlet.HandlerExceptionResolver;

import java.util.Arrays;
import java.util.List;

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
            ObjectProvider<ObjectMapper> objectMapperProvider,
            @Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptionResolver) throws Exception {
        JwtAuthenticationFilter jwtFilter = new JwtAuthenticationFilter(jwtTokenService);
        int apiRateLimitPerMinute = environment.getProperty(
                "ledgerguard.security.api-rate-limit-per-minute",
                Integer.class,
                300
        );
        ApiRateLimitFilter rateLimitFilter = new ApiRateLimitFilter(
                apiRateLimitPerMinute,
                objectMapperProvider.getIfAvailable(ObjectMapper::new)
        );
        boolean allowDevAuth = environment.acceptsProfiles(Profiles.of("local | dev | test"))
                && environment.getProperty("ledgerguard.security.dev-auth-enabled", Boolean.class, Boolean.FALSE);

        return http
                .cors(Customizer.withDefaults())
                .csrf(AbstractHttpConfigurer::disable)
                .headers(headers -> headers
                        .contentTypeOptions(Customizer.withDefaults())
                        .frameOptions(HeadersConfigurer.FrameOptionsConfig::deny)
                        .referrerPolicy(referrer -> referrer
                                .policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        .contentSecurityPolicy(csp -> csp.policyDirectives(
                                "default-src 'self'; script-src 'self'; style-src 'self'; "
                                        + "img-src 'self' data:; connect-src 'self'; "
                                        + "object-src 'none'; base-uri 'self'; frame-ancestors 'none'"))
                )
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
                                    "/api/v1/accounts"
                            ).hasAnyRole("OPS_MAKER", "OPS_CHECKER", "ADMIN")
                            .requestMatchers(HttpMethod.POST,
                                    "/api/v1/journals",
                                    "/api/v1/payments"
                            ).hasAnyRole("INGESTION", "ADMIN")
                            .requestMatchers(HttpMethod.POST,
                                    "/api/v1/journals/*/reversal-requests"
                            ).hasAnyRole("OPS_MAKER", "OPS_CHECKER", "SENIOR_CHECKER", "ADMIN")
                            .requestMatchers(HttpMethod.POST,
                                    "/api/v1/reversal-requests/*/approve",
                                    "/api/v1/reversal-requests/*/reject",
                                    "/api/v1/journals/*/reverse"
                            ).hasAnyRole("OPS_CHECKER", "SENIOR_CHECKER", "ADMIN")
                            .requestMatchers(HttpMethod.POST,
                                    "/api/v1/reconciliation/breaks/*/dismiss-duplicate"
                            ).hasAnyRole("OPS_MAKER", "OPS_CHECKER", "SENIOR_CHECKER", "ADMIN")
                            .requestMatchers(HttpMethod.POST,
                                    "/api/v1/reconciliation/batches/**",
                                    "/api/v1/triage/breaks/**",
                                    "/api/v1/approvals"
                            ).hasAnyRole("OPS_MAKER", "ADMIN")
                            .requestMatchers(HttpMethod.POST,
                                    "/api/v1/approvals/*/decision"
                            ).hasAnyRole("OPS_CHECKER", "SENIOR_CHECKER", "ADMIN")
                            .requestMatchers(HttpMethod.GET,
                                    "/api/v1/accounts/**",
                                    "/api/v1/journals/**",
                                    "/api/v1/reconciliation/**"
                            ).hasAnyRole("OPS_MAKER", "OPS_CHECKER", "SENIOR_CHECKER", "AUDITOR", "ADMIN", "INGESTION")
                            .requestMatchers(HttpMethod.GET,
                                    "/api/v1/reversal-requests",
                                    "/api/v1/reversal-requests/**",
                                    "/api/v1/approvals/**",
                                    "/api/v1/audit/**"
                            ).hasAnyRole("OPS_MAKER", "OPS_CHECKER", "SENIOR_CHECKER", "AUDITOR", "ADMIN")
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
                .addFilterAfter(rateLimitFilter, JwtAuthenticationFilter.class)
                .build();
    }

    @Bean
    CorsConfigurationSource corsConfigurationSource(
            @Value("${ledgerguard.security.cors-allowed-origins:}") String allowedOrigins) {
        CorsConfiguration configuration = new CorsConfiguration();
        List<String> origins = Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .toList();
        if (!origins.isEmpty()) {
            configuration.setAllowedOriginPatterns(origins);
            configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
            configuration.setAllowedHeaders(List.of(
                    "Authorization",
                    "Content-Type",
                    "Idempotency-Key",
                    "X-Correlation-Id",
                    "X-User-Id"
            ));
            configuration.setExposedHeaders(List.of("X-Correlation-Id"));
            configuration.setAllowCredentials(false);
        }
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
