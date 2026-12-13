package com.walter.library.auth.service;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

import com.walter.library.audit.AuditLog;
import com.walter.library.auth.dto.RegisterRequest;
import com.walter.library.common.ApiError;
import com.walter.library.notification.NotificationOutbox;
import com.walter.library.security.Tokens;
import com.walter.library.user.model.User;
import com.walter.library.user.repository.UserRepository;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {
    public static final long REFRESH_SECONDS = 30L * 24 * 60 * 60;
    private final JdbcClient jdbc;
    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final Tokens tokens;
    private final NotificationOutbox outbox;
    private final AuditLog audit;
    private final String dummyHash;

    public AuthService(JdbcClient jdbc, UserRepository users, PasswordEncoder passwords, Tokens tokens,
                       NotificationOutbox outbox, AuditLog audit) {
        this.jdbc = jdbc;
        this.users = users;
        this.passwords = passwords;
        this.tokens = tokens;
        this.outbox = outbox;
        this.audit = audit;
        dummyHash = passwords.encode(Tokens.random());
    }

    public static String email(String value) {
        return value.strip().toLowerCase(Locale.ROOT);
    }

    @Transactional
    public void register(RegisterRequest request) {
        validatePassword(request.password());
        var created = jdbc.sql("""
            INSERT INTO users (name,email,password,role,enabled,email_verified,created_at,updated_at)
            VALUES (?,?,?,'READER',true,false,now(),now()) ON CONFLICT DO NOTHING RETURNING id
            """).params(request.name().strip(), email(request.email()), passwords.encode(request.password()))
            .query(Long.class).optional();
        created.ifPresentOrElse(user -> issueAccountToken(user, "VERIFY", lifetime("VERIFY")),
            () -> requestAccountToken(request.email(), "VERIFY"));
    }

    @Transactional
    public Session login(String email, String password) {
        var account = users.lockByNormalizedEmail(email(email));
        if (password.getBytes(StandardCharsets.UTF_8).length > 72 || password.indexOf(0) >= 0
            || !passwords.matches(password, account.map(User::getPassword).orElse(dummyHash))
            || account.isEmpty() || !account.get().isEnabled()) {
            throw unauthorized();
        }
        long user = account.get().getId();
        UUID session = UUID.randomUUID();
        Instant expires = Instant.now().plusSeconds(REFRESH_SECONDS);
        jdbc.sql("INSERT INTO auth_sessions(id,user_id,expires_at) VALUES (?,?,?)")
            .params(session, user, Timestamp.from(expires)).update();
        return issueSession(user, session, expires);
    }

    @Transactional
    public Session refresh(String rawToken) {
        if (!isToken(rawToken)) {
            return null;
        }
        String hash = Tokens.hash(rawToken);
        Long user = jdbc.sql("""
            SELECT s.user_id FROM refresh_tokens t JOIN auth_sessions s ON s.id=t.session_id WHERE t.hash=?
            """).param(hash).query(Long.class).optional().orElse(null);
        if (user == null || !jdbc.sql("SELECT enabled FROM users WHERE id=? FOR NO KEY UPDATE")
            .param(user).query(Boolean.class).optional().orElse(false)) {
            return null;
        }
        var token = jdbc.sql("""
            SELECT s.id,s.user_id,s.expires_at,t.used_at IS NOT NULL AS used,
                s.revoked_at IS NOT NULL AS revoked
            FROM refresh_tokens t JOIN auth_sessions s ON s.id=t.session_id
            WHERE t.hash=? FOR UPDATE OF s,t
            """).param(hash).query((rs, row) -> new Refresh(rs.getObject("id", UUID.class),
                rs.getLong("user_id"), rs.getTimestamp("expires_at").toInstant(), rs.getBoolean("used"),
                rs.getBoolean("revoked"))).optional().orElse(null);
        if (token == null || token.revoked() || !token.expires().isAfter(Instant.now())) {
            return null;
        }
        if (token.used()) {
            revoke(token.id());
            audit.record(token.user(), "REFRESH_REUSED", token.user());
            return null;
        }
        jdbc.sql("UPDATE refresh_tokens SET used_at=now() WHERE hash=?").param(hash).update();
        return issueSession(token.user(), token.id(), token.expires());
    }

    @Transactional
    public void logout(String rawToken) {
        if (isToken(rawToken)) {
            jdbc.sql("SELECT session_id FROM refresh_tokens WHERE hash=?").param(Tokens.hash(rawToken))
                .query(UUID.class).optional().ifPresent(this::revoke);
        }
    }

    @Transactional
    public void verify(String token) {
        long user = consume(token, "VERIFY");
        int updated = jdbc.sql("UPDATE users SET email_verified=true,updated_at=now() WHERE id=? AND NOT email_verified")
            .param(user).update();
        if (updated == 1) {
            outbox.enqueue(user, null, "WELCOME", "welcome:" + user, "Te damos la bienvenida a SuperLibrary",
                "Tu correo está verificado. Ya puedes explorar el catálogo y solicitar préstamos.", "/user");
        }
    }

    @Transactional
    public void requestAccountToken(String email, String purpose) {
        String condition = "VERIFY".equals(purpose) ? " AND NOT email_verified" : "";
        jdbc.sql("SELECT id FROM users WHERE lower(email)=? AND enabled" + condition + " FOR UPDATE")
            .param(email(email)).query(Long.class).optional().ifPresent(user -> {
                // Avoid replacing a fresh token while the delivery worker is picking it up.
                if (jdbc.sql("""
                    SELECT EXISTS(SELECT 1 FROM account_tokens
                        WHERE user_id=? AND purpose=? AND expires_at > now() + (? * interval '1 second'))
                    """).params(user, purpose, lifetime(purpose) - 60).query(Boolean.class).single()) {
                    return;
                }
                jdbc.sql("DELETE FROM account_tokens WHERE user_id=? AND purpose=?").params(user, purpose).update();
                jdbc.sql("""
                    UPDATE notifications SET status='FAILED',body=NULL
                    WHERE user_id=? AND type=? AND status='PENDING'
                    """).params(user, purpose).update();
                issueAccountToken(user, purpose, lifetime(purpose));
            });
    }

    @Transactional
    public void reset(String token, String password) {
        validatePassword(password);
        long user = consume(token, "RESET");
        jdbc.sql("UPDATE users SET password=?,updated_at=now() WHERE id=?")
            .params(passwords.encode(password), user).update();
        jdbc.sql("UPDATE auth_sessions SET revoked_at=now() WHERE user_id=? AND revoked_at IS NULL").param(user).update();
    }

    private long consume(String token, String purpose) {
        if (!isToken(token)) {
            throw invalidLink();
        }
        String hash = Tokens.hash(token);
        long user = jdbc.sql("""
            SELECT u.id FROM users u JOIN account_tokens t ON t.user_id=u.id
            WHERE u.enabled AND t.hash=? AND t.purpose=? FOR UPDATE OF u
            """).params(hash, purpose).query(Long.class).optional().orElseThrow(AuthService::invalidLink);
        jdbc.sql("DELETE FROM account_tokens WHERE hash=? AND purpose=? AND expires_at>now() RETURNING user_id")
            .params(hash, purpose).query(Long.class).optional().orElseThrow(AuthService::invalidLink);
        return user;
    }

    private void issueAccountToken(long user, String purpose, long seconds) {
        String token = Tokens.random();
        Instant expires = Instant.now().plusSeconds(seconds);
        jdbc.sql("INSERT INTO account_tokens(hash,user_id,purpose,expires_at) VALUES (?,?,?,?)")
            .params(Tokens.hash(token), user, purpose, Timestamp.from(expires)).update();
        outbox.account(user, purpose, token, expires);
    }

    private Session issueSession(long user, UUID session, Instant expires) {
        String refresh = Tokens.random();
        jdbc.sql("INSERT INTO refresh_tokens(hash,session_id) VALUES (?,?)")
            .params(Tokens.hash(refresh), session).update();
        return new Session(tokens.access(user, session), refresh, expires);
    }

    private void revoke(UUID session) {
        jdbc.sql("UPDATE auth_sessions SET revoked_at=now() WHERE id=? AND revoked_at IS NULL").param(session).update();
    }

    private static long lifetime(String purpose) {
        return "VERIFY".equals(purpose) ? 86400 : 1800;
    }

    public static ApiError unauthorized() {
        return new ApiError(HttpStatus.UNAUTHORIZED, "Credenciales inválidas");
    }

    private static ApiError invalidLink() {
        return ApiError.badRequest("El enlace es inválido o ha vencido");
    }

    private static boolean isToken(String token) {
        return token != null && token.matches("[A-Za-z0-9_-]{43}");
    }

    private static void validatePassword(String password) {
        if (password.getBytes(StandardCharsets.UTF_8).length > 72 || password.indexOf(0) >= 0) {
            throw ApiError.badRequest("La contraseña debe ocupar como máximo 72 bytes y no contener caracteres nulos");
        }
    }

    private record Refresh(UUID id, long user, Instant expires, boolean used, boolean revoked) {}
    public record Session(String access, String refresh, Instant expires) {}
}
