package com.walter.library.user.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;

import com.walter.library.audit.AuditLog;
import com.walter.library.common.ApiError;
import com.walter.library.common.Pages;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AdminService {
    private static final String USER_FIELDS = "id,name,email,role,enabled,email_verified,created_at,updated_at";
    private final JdbcClient jdbc;
    private final AuditLog audit;

    public AdminService(JdbcClient jdbc, AuditLog audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public Map<String, String> health() {
        jdbc.sql("SELECT 1").query(Integer.class).single();
        return Map.of("status", "UP");
    }

    public Pages<UserView> users(int page, int size) {
        int offset = Pages.offset(page, size);
        return Pages.of(jdbc.sql("SELECT " + USER_FIELDS + " FROM users ORDER BY id DESC LIMIT ? OFFSET ?")
            .params(size + 1, offset).query(AdminService::map).list(), page, size);
    }

    @Transactional
    public UserView enable(long admin, long id, boolean enabled) {
        if (id == admin && !enabled) {
            throw ApiError.conflict("Un administrador no puede deshabilitar su propia cuenta");
        }
        var changed = jdbc.sql("""
            UPDATE users SET enabled=?,updated_at=now() WHERE id=? AND role='READER' RETURNING
            """ + " " + USER_FIELDS).params(enabled, id).query(AdminService::map).optional()
            .orElseThrow(ApiError::missing);
        if (!enabled) {
            jdbc.sql("UPDATE auth_sessions SET revoked_at=now() WHERE user_id=? AND revoked_at IS NULL")
                .param(id).update();
        }
        audit.record(admin, enabled ? "USER_ENABLED" : "USER_DISABLED", id);
        return changed;
    }

    public Pages<AuditEntry> audit(int page, int size) {
        int offset = Pages.offset(page, size);
        return Pages.of(jdbc.sql("SELECT * FROM audit_logs ORDER BY id DESC LIMIT ? OFFSET ?")
            .params(size + 1, offset).query((rs, row) -> new AuditEntry(rs.getLong("id"),
                rs.getObject("actor_id", Long.class), rs.getString("action"),
                rs.getObject("resource_id", Long.class), rs.getTimestamp("created_at").toInstant()))
            .list(), page, size);
    }

    public Map<String, Long> stats() {
        return jdbc.sql("""
            SELECT (SELECT count(*) FROM users WHERE role='READER') AS readers,
                (SELECT count(*) FROM users WHERE role='READER' AND enabled AND email_verified) AS verified_readers,
                (SELECT count(*) FROM loans WHERE status='PENDING') AS pending_loans,
                (SELECT count(*) FROM loans WHERE status='ACTIVE' AND due_date>now()) AS active_loans,
                (SELECT count(*) FROM loans WHERE status='OVERDUE' OR (status='ACTIVE' AND due_date<=now())) AS overdue_loans,
                (SELECT count(*) FROM conversations WHERE status IN ('OPEN','IN_PROGRESS')) AS open_conversations
            """).query((rs, row) -> Map.of("readers", rs.getLong(1), "verifiedReaders", rs.getLong(2),
                "pendingLoans", rs.getLong(3), "activeLoans", rs.getLong(4), "overdueLoans", rs.getLong(5),
                "openConversations", rs.getLong(6))).single();
    }

    private static UserView map(ResultSet rs, int row) throws SQLException {
        return new UserView(rs.getLong("id"), rs.getString("name"), rs.getString("email"),
            rs.getString("role"), rs.getBoolean("enabled"), rs.getBoolean("email_verified"),
            rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());
    }

    public record UserView(long id, String name, String email, String role, boolean enabled, boolean emailVerified,
                    Instant createdAt, Instant updatedAt) {}
    public record AuditEntry(long id, Long actorId, String action, Long resourceId, Instant createdAt) {}
}
