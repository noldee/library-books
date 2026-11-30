package com.walter.library.auth.service;

import java.time.Instant;

import com.walter.library.common.ApiError;
import com.walter.library.security.Tokens;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class RateLimiter {
    private final JdbcClient jdbc;

    public RateLimiter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void check(String action, String subject, int maximum) {
        long bucket = Instant.now().getEpochSecond() / 900;
        int attempts = jdbc.sql("""
            INSERT INTO rate_limits(action, subject, bucket, attempts) VALUES (?,?,?,1)
            ON CONFLICT (action, subject, bucket) DO UPDATE SET attempts=rate_limits.attempts+1
            RETURNING attempts
            """).params(action, Tokens.hash(subject), bucket).query(Integer.class).single();
        if (attempts > maximum) {
            throw new ApiError(HttpStatus.TOO_MANY_REQUESTS, "Demasiados intentos. Vuelve a intentarlo más tarde");
        }
    }
}
