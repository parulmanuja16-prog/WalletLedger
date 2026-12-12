package com.airtribe.payment.WalletLedger.filter;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.airtribe.payment.WalletLedger.dto.ApiErrorResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class IdempotencyFilter extends OncePerRequestFilter {
    private static final String HEADER_NAME = "Idempotency-Key";
    private static final String UNIQUE_CONSTRAINT = "idempotency_keys_user_key_unique";
    private static final Pattern USER_WALLETS_PATH = Pattern.compile("^/users/(\\d+)/wallets/?$");
    private static final Pattern USER_STATEMENT_ASK_PATH = Pattern.compile("^/users/(\\d+)/statement/ask/?$");
    private static final Pattern TRANSFER_REVERSAL_PATH = Pattern.compile("^/transfers/(\\d+)/reverse/?$");
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ObjectMapper objectMapper;

    public IdempotencyFilter(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        String header = getSingleHeader(request, HEADER_NAME);
        UUID key = parseUuid(header);
        if (key == null) {
            writeError(response, HttpServletResponse.SC_BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY",
                    HEADER_NAME + " header is required and must contain a UUID",
                    requestId(request));
            return;
        }

        byte[] requestBody = request.getInputStream().readAllBytes();
        byte[] requestHash = sha256(requestBody);
        Long userId = resolveUserId(request, requestBody);
        ReplayableRequest wrappedRequest = new ReplayableRequest(request, requestBody);
        ContentCachingResponseWrapper wrappedResponse = new ContentCachingResponseWrapper(response);

        try {
            Boolean processed = transaction.execute(status -> {
                Boolean lockAcquired = jdbc.queryForObject("""
                        SELECT pg_try_advisory_xact_lock(hashtextextended(?, 0))
                        """, Boolean.class, advisoryLockKey(userId, key));
                if (!Boolean.TRUE.equals(lockAcquired)) {
                    return Boolean.FALSE;
                }

                insertKey(userId, key, requestHash);
                try {
                    filterChain.doFilter(wrappedRequest, wrappedResponse);
                } catch (IOException | ServletException exception) {
                    throw new FilterChainFailure(exception);
                }

                if (status.isRollbackOnly()) {
                    status.setRollbackOnly();
                    return Boolean.TRUE;
                }

                byte[] responseBody = wrappedResponse.getContentAsByteArray();
                jdbc.update("""
                        UPDATE idempotency_keys
                           SET status = 'completed', response_code = ?, response_body = ?
                         WHERE user_id IS NOT DISTINCT FROM CAST(? AS BIGINT)
                           AND idempotency_key = ?
                        """, wrappedResponse.getStatus(), responseBody, userId, key);
                return Boolean.TRUE;
            });
            if (!Boolean.TRUE.equals(processed)) {
                writeError(response, HttpServletResponse.SC_CONFLICT, "IDEMPOTENCY_IN_PROGRESS",
                        "A request with this Idempotency-Key is still processing",
                        requestId(request));
                return;
            }
            wrappedResponse.copyBodyToResponse();
        } catch (DataIntegrityViolationException exception) {
            if (!isIdempotencyKeyConflict(exception)) {
                throw exception;
            }
            replayOrReject(request, response, userId, key, requestHash, exception);
        } catch (FilterChainFailure exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof IOException ioException) {
                throw ioException;
            }
            throw (ServletException) cause;
        }
    }

    private static String advisoryLockKey(Long userId, UUID key) {
        return (userId == null ? "global" : userId.toString()) + ":" + key;
    }

    private void insertKey(Long userId, UUID key, byte[] requestHash) {
        PreparedStatementCreator statementCreator = connection -> {
            PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO idempotency_keys (user_id, idempotency_key, request_hash, status)
                    VALUES (?, ?, ?, 'processing')
                    """);
            if (userId == null) {
                statement.setNull(1, Types.BIGINT);
            } else {
                statement.setLong(1, userId);
            }
            statement.setObject(2, key);
            statement.setBytes(3, requestHash);
            return statement;
        };
        jdbc.update(statementCreator);
    }

    private void replayOrReject(
            HttpServletRequest request,
            HttpServletResponse response,
            Long userId,
            UUID key,
            byte[] requestHash,
            DataIntegrityViolationException conflict) throws IOException {
        List<StoredResponse> records = jdbc.query("""
                SELECT request_hash, status, response_code, response_body
                  FROM idempotency_keys
                 WHERE user_id IS NOT DISTINCT FROM CAST(? AS BIGINT)
                   AND idempotency_key = ?
                """, (resultSet, rowNumber) ->
                new StoredResponse(
                        resultSet.getBytes("request_hash"),
                        resultSet.getString("status"),
                        resultSet.getInt("response_code"),
                        resultSet.getBytes("response_body")),
                userId, key);

        if (records.isEmpty()) {
            throw conflict;
        }

        StoredResponse stored = records.getFirst();
        if (!MessageDigest.isEqual(stored.requestHash(), requestHash)) {
            writeError(response, 422, "IDEMPOTENCY_KEY_REUSED",
                    "Idempotency-Key was already used with a different request body",
                    requestId(request));
            return;
        }
        if (!"completed".equals(stored.status())) {
            writeError(response, HttpServletResponse.SC_CONFLICT, "IDEMPOTENCY_IN_PROGRESS",
                    "A request with this Idempotency-Key is still processing",
                    requestId(request));
            return;
        }

        response.setStatus(stored.responseCode());
        response.setContentType("application/json");
        response.getOutputStream().write(stored.responseBody());
    }

    private Long resolveUserId(HttpServletRequest request, byte[] requestBody) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        Matcher walletPath = USER_WALLETS_PATH.matcher(path);
        if (walletPath.matches()) {
            return Long.valueOf(walletPath.group(1));
        }

        Matcher statementPath = USER_STATEMENT_ASK_PATH.matcher(path);
        if (statementPath.matches()) {
            return Long.valueOf(statementPath.group(1));
        }

        if ("/users".equals(path) || "/users/".equals(path)) {
            return null;
        }

        Matcher reversalPath = TRANSFER_REVERSAL_PATH.matcher(path);
        if (reversalPath.matches()) {
            try {
                long transferId = Long.parseLong(reversalPath.group(1));
                List<Long> userIds = jdbc.query("""
                        SELECT initiated_by_user_id
                          FROM transfers
                         WHERE id = ? AND initiated_by_user_id IS NOT NULL
                        """, (resultSet, rowNumber) -> resultSet.getLong("initiated_by_user_id"),
                        transferId);
                return userIds.isEmpty() ? null : userIds.getFirst();
            } catch (NumberFormatException exception) {
                return null;
            }
        }

        try {
            JsonNode body = objectMapper.readTree(requestBody);
            JsonNode userId = body == null ? null : body.get("initiatedByUserId");
            if (userId == null && body != null) {
                userId = body.get("userId");
            }
            if (userId != null && userId.isIntegralNumber() && userId.canConvertToLong()) {
                return userId.longValue();
            }
        } catch (JacksonException ignored) {
            return null;
        }
        return null;
    }

    private static String getSingleHeader(HttpServletRequest request, String name) {
        Enumeration<String> values = request.getHeaders(name);
        if (!values.hasMoreElements()) {
            return null;
        }
        String value = values.nextElement();
        return values.hasMoreElements() ? null : value;
    }

    private static UUID parseUuid(String value) {
        if (value == null) {
            return null;
        }
        try {
            UUID parsed = UUID.fromString(value);
            return parsed.toString().equalsIgnoreCase(value) ? parsed : null;
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    private static byte[] sha256(byte[] body) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(body);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is not available", exception);
        }
    }

    private static boolean isIdempotencyKeyConflict(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException
                    && "23505".equals(sqlException.getSQLState())
                    && sqlException.getMessage() != null
                    && sqlException.getMessage().contains(UNIQUE_CONSTRAINT)) {
                return true;
            }
        }
        return false;
    }

    private String requestId(HttpServletRequest request) {
        Object value = request.getAttribute(RequestIdFilter.REQUEST_ID_ATTRIBUTE);
        return value instanceof String requestId ? requestId : "unknown";
    }

    private void writeError(
            HttpServletResponse response, int status, String code, String message, String requestId)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getOutputStream().write(
                objectMapper.writeValueAsBytes(new ApiErrorResponse(code, message, requestId)));
    }

    private record StoredResponse(byte[] requestHash, String status, int responseCode, byte[] responseBody) {
    }

    private static final class FilterChainFailure extends RuntimeException {
        private FilterChainFailure(Exception cause) {
            super(cause);
        }
    }

    private static final class ReplayableRequest extends HttpServletRequestWrapper {
        private final byte[] body;

        private ReplayableRequest(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = Arrays.copyOf(body, body.length);
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream input = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return input.read();
                }

                @Override
                public boolean isFinished() {
                    return input.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    throw new UnsupportedOperationException("Asynchronous request reads are not supported");
                }
            };
        }

        @Override
        public BufferedReader getReader() throws IOException {
            Charset charset = getCharacterEncoding() == null
                    ? StandardCharsets.UTF_8
                    : Charset.forName(getCharacterEncoding());
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
    }
}
