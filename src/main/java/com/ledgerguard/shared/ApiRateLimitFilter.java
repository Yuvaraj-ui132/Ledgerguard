package com.ledgerguard.shared;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory per-principal / per-client-IP token-bucket rate-limit filter for {@code /api/v1/**}.
 * Emits RFC 9457 {@link ProblemDetail} with HTTP 429 and {@code Retry-After} when exhausted.
 */
public class ApiRateLimitFilter extends OncePerRequestFilter {

    private static final double WINDOW_MILLIS = 60_000.0d;
    private static final long STALE_EVICT_MILLIS = 120_000L;
    private static final int MAX_TRACKED_BUCKETS = 10_000;
    private static final String RATE_LIMIT_TYPE = "https://ledgerguard.io/errors/rate-limit-exceeded";

    private final int maxRequestsPerMinute;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();

    public ApiRateLimitFilter(int maxRequestsPerMinute, ObjectMapper objectMapper) {
        this(maxRequestsPerMinute, objectMapper, Clock.systemUTC());
    }

    ApiRateLimitFilter(int maxRequestsPerMinute, ObjectMapper objectMapper, Clock clock) {
        if (maxRequestsPerMinute < 1) {
            throw new IllegalArgumentException("ledgerguard.security.api-rate-limit-per-minute must be >= 1");
        }
        this.maxRequestsPerMinute = maxRequestsPerMinute;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) {
            return true;
        }
        String contextPath = request.getContextPath();
        String path = (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath))
                ? uri.substring(contextPath.length())
                : uri;
        return !path.startsWith("/api/v1/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String bucketKey = resolveBucketKey(request);
        long nowMillis = clock.millis();
        if (buckets.size() > MAX_TRACKED_BUCKETS) {
            buckets.entrySet().removeIf(entry -> entry.getValue().isStale(nowMillis));
        }

        TokenBucket bucket = buckets.computeIfAbsent(bucketKey, ignored -> new TokenBucket(maxRequestsPerMinute, nowMillis));
        RateLimitResult result = bucket.tryAcquire(maxRequestsPerMinute, nowMillis);

        response.setHeader("X-RateLimit-Limit", String.valueOf(maxRequestsPerMinute));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(result.remaining()));

        if (result.allowed()) {
            filterChain.doFilter(request, response);
            return;
        }

        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("Retry-After", String.valueOf(result.retryAfterSeconds()));

        Map<String, Object> problemBody = new LinkedHashMap<>();
        problemBody.put("type", RATE_LIMIT_TYPE);
        problemBody.put("title", "Too Many Requests");
        problemBody.put("status", HttpStatus.TOO_MANY_REQUESTS.value());
        problemBody.put("detail",
                "API rate limit exceeded (" + maxRequestsPerMinute + " requests/minute). Please retry later.");
        problemBody.put("instance", request.getRequestURI());
        String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
        if (correlationId != null && !correlationId.isBlank()) {
            problemBody.put("correlationId", correlationId);
        }
        problemBody.put("timestamp", Instant.now(clock).toString());

        objectMapper.writeValue(response.getWriter(), problemBody);
    }

    private String resolveBucketKey(HttpServletRequest request) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null
                && auth.isAuthenticated()
                && !(auth instanceof AnonymousAuthenticationToken)
                && auth.getName() != null
                && !auth.getName().isBlank()) {
            return "principal:" + auth.getName();
        }
        String remoteAddr = request.getRemoteAddr();
        return "ip:" + ((remoteAddr == null || remoteAddr.isBlank()) ? "unknown" : remoteAddr.trim());
    }

    private record RateLimitResult(boolean allowed, long remaining, long retryAfterSeconds) {
    }

    private static final class TokenBucket {
        private double tokens;
        private long lastRefillMillis;

        private TokenBucket(int capacity, long nowMillis) {
            this.tokens = capacity;
            this.lastRefillMillis = nowMillis;
        }

        private synchronized RateLimitResult tryAcquire(int capacity, long nowMillis) {
            long elapsedMillis = Math.max(0L, nowMillis - lastRefillMillis);
            if (elapsedMillis > 0L) {
                double refill = (elapsedMillis * (double) capacity) / WINDOW_MILLIS;
                tokens = Math.min(capacity, tokens + refill);
                lastRefillMillis = nowMillis;
            }
            if (tokens >= 1.0d) {
                tokens -= 1.0d;
                return new RateLimitResult(true, Math.max(0L, (long) Math.floor(tokens)), 0L);
            }
            double missing = 1.0d - tokens;
            long retryAfterSeconds = Math.max(1L, (long) Math.ceil((missing * 60.0d) / capacity));
            return new RateLimitResult(false, 0L, retryAfterSeconds);
        }

        private synchronized boolean isStale(long nowMillis) {
            return nowMillis - lastRefillMillis >= STALE_EVICT_MILLIS;
        }
    }
}
