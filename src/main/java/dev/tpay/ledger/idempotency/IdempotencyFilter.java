package dev.tpay.ledger.idempotency;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.tpay.ledger.config.AppProperties;
import dev.tpay.ledger.security.AuthPrincipal;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

/**
 * Exactly-once HTTP semantics for money-moving POSTs, driven by the {@code Idempotency-Key} header.
 *
 * <pre>
 * key = idem:&lt;userId&gt;:&lt;Idempotency-Key&gt;      (scoped per user, so keys cannot collide or leak across users)
 * 1. SET NX {state: IN_PROGRESS, payloadHash}   short TTL   -> we own the request, run the handler
 * 2. handler 2xx   -> SET {state: COMPLETED, payloadHash, status, body}   24h TTL
 *    handler error -> DEL key (a failed request moved no money, so the client may retry with the same key)
 * 3. key exists:  different payload hash -> 422 | IN_PROGRESS -> 409 | COMPLETED -> replay stored response
 * </pre>
 *
 * The DB also has a unique (initiator, idempotency_key) index, so even a Redis flush cannot cause a double posting.
 * Not a Spring bean on purpose (registered inside the security chain, after authentication).
 */
public class IdempotencyFilter extends OncePerRequestFilter {

    public static final String HEADER = "Idempotency-Key";
    public static final String REPLAYED_HEADER = "Idempotent-Replayed";

    private static final Logger log = LoggerFactory.getLogger(IdempotencyFilter.class);
    private static final Set<String> PROTECTED_PATHS =
            Set.of("/api/v1/transfers", "/api/v1/payments", "/api/v1/accounts/top-up");
    private static final Duration IN_PROGRESS_TTL = Duration.ofSeconds(120);
    private static final int MAX_KEY_LENGTH = 128;

    record Stored(String state, String hash, int status, String contentType, String body) {
        static final String IN_PROGRESS = "IN_PROGRESS";
        static final String COMPLETED = "COMPLETED";
    }

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final Duration completedTtl;

    public IdempotencyFilter(StringRedisTemplate redis, ObjectMapper mapper, AppProperties props) {
        this.redis = redis;
        this.mapper = mapper;
        this.completedTtl = Duration.ofHours(props.idempotency().ttlHours());
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod())
                || !PROTECTED_PATHS.contains(request.getRequestURI())
                || request.getHeader(HEADER) == null;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof AuthPrincipal principal)) {
            chain.doFilter(request, response);   // the security layer will answer 401
            return;
        }

        String key = request.getHeader(HEADER).trim();
        if (key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            writeError(response, 400, "INVALID_IDEMPOTENCY_KEY", "Idempotency-Key must be 1-128 characters");
            return;
        }

        byte[] body = request.getInputStream().readAllBytes();
        String hash = sha256(request.getMethod() + " " + request.getRequestURI() + "\n", body);
        String redisKey = "idem:" + principal.userId() + ":" + key;

        try {
            boolean owner = Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(
                    redisKey, mapper.writeValueAsString(new Stored(Stored.IN_PROGRESS, hash, 0, null, null)),
                    IN_PROGRESS_TTL));
            if (!owner) {
                handleExisting(redisKey, hash, response);
                return;
            }
            execute(new CachedBodyRequest(request, body), response, chain, redisKey, key, hash);
        } catch (DataAccessException e) {
            log.error("Redis unavailable for idempotency check", e);
            writeError(response, 503, "IDEMPOTENCY_STORE_UNAVAILABLE",
                    "Cannot guarantee exactly-once processing right now, please retry");
        }
    }

    private void execute(HttpServletRequest request, HttpServletResponse response, FilterChain chain,
                         String redisKey, String key, String hash) throws IOException, ServletException {
        ContentCachingResponseWrapper wrapped = new ContentCachingResponseWrapper(response);
        try {
            chain.doFilter(request, wrapped);
            int status = wrapped.getStatus();
            if (status >= 200 && status < 300) {
                String contentType = wrapped.getContentType();
                String payload = new String(wrapped.getContentAsByteArray(), StandardCharsets.UTF_8);
                redis.opsForValue().set(redisKey, mapper.writeValueAsString(
                        new Stored(Stored.COMPLETED, hash, status, contentType, payload)), completedTtl);
            } else {
                redis.delete(redisKey);   // failed => nothing was posted => key may be reused
            }
        } catch (IOException | ServletException | RuntimeException e) {
            safeDelete(redisKey);
            throw e;
        } finally {
            wrapped.setHeader(HEADER, key);
            wrapped.setHeader(REPLAYED_HEADER, "false");
            wrapped.copyBodyToResponse();
        }
    }

    private void handleExisting(String redisKey, String hash, HttpServletResponse response) throws IOException {
        String raw = redis.opsForValue().get(redisKey);
        if (raw == null) {   // expired/deleted between SETNX and GET: let the client simply retry
            response.setHeader("Retry-After", "1");
            writeError(response, 409, "IDEMPOTENCY_RETRY", "Request state changed, please retry");
            return;
        }
        Stored stored = mapper.readValue(raw, Stored.class);
        if (!stored.hash().equals(hash)) {
            writeError(response, 422, "IDEMPOTENCY_KEY_REUSED",
                    "This Idempotency-Key was already used with a different request payload");
        } else if (Stored.IN_PROGRESS.equals(stored.state())) {
            response.setHeader("Retry-After", "1");
            writeError(response, 409, "REQUEST_IN_PROGRESS", "A request with this Idempotency-Key is still being processed");
        } else {
            response.setStatus(stored.status());
            response.setHeader(REPLAYED_HEADER, "true");
            if (stored.contentType() != null) {
                response.setContentType(stored.contentType());
            }
            response.getOutputStream().write(stored.body().getBytes(StandardCharsets.UTF_8));
        }
    }

    private void safeDelete(String redisKey) {
        try {
            redis.delete(redisKey);
        } catch (DataAccessException e) {
            log.warn("Could not release idempotency key {}", redisKey, e);
        }
    }

    private void writeError(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(mapper.writeValueAsString(
                Map.of("error", code, "message", message, "timestamp", Instant.now().toString())));
    }

    private static String sha256(String prefix, byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(prefix.getBytes(StandardCharsets.UTF_8));
            digest.update(body);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Re-playable request body (the original stream was consumed to compute the payload hash). */
    private static final class CachedBodyRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return in.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public int read() {
                    return in.read();
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
