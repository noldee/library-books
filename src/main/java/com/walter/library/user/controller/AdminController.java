package com.walter.library.user.controller;

import java.util.Map;

import com.walter.library.common.Pages;
import com.walter.library.user.service.AdminService;
import com.walter.library.user.service.AdminService.AuditEntry;
import com.walter.library.user.service.AdminService.UserView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;

import static com.walter.library.security.SecurityConfig.userId;

@RestController
@RequestMapping("/api/v1")
class AdminController {
    private final AdminService admin;
    private final org.springframework.jdbc.core.simple.JdbcClient jdbc;

    AdminController(AdminService admin, org.springframework.jdbc.core.simple.JdbcClient jdbc) {
        this.admin = admin;
        this.jdbc = jdbc;
    }

    @GetMapping("/me")
    Map<String, Object> profile(JwtAuthenticationToken actor) {
        return jdbc.sql("SELECT id, name, email, role, email_verified AS verified FROM users WHERE id=?")
            .param(userId(actor)).query().singleRow();
    }

    @GetMapping("/health")
    Map<String, String> health() {
        return admin.health();
    }

    @GetMapping("/admin/users")
    Pages<UserView> users(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return admin.users(page, size);
    }

    @PatchMapping("/admin/users/{id}")
    UserView enable(JwtAuthenticationToken actor, @PathVariable long id, @Valid @RequestBody Enabled body) {
        return admin.enable(userId(actor), id, body.enabled());
    }

    @GetMapping("/admin/audit")
    Pages<AuditEntry> audit(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return admin.audit(page, size);
    }

    @GetMapping("/admin/statistics")
    Map<String, Long> stats() {
        return admin.stats();
    }

    record Enabled(@NotNull Boolean enabled) {}
}
