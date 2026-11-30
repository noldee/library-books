package com.walter.library.audit;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class AuditLog {
    private final JdbcClient jdbc;

    public AuditLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void record(long actor, String action, long resource) {
        jdbc.sql("INSERT INTO audit_logs(actor_id, action, resource_id) VALUES (?,?,?)")
            .params(actor, action, resource).update();
    }
}
