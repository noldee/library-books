package com.walter.library.user.controller;

import java.util.Map;

import com.walter.library.common.Pages;
import com.walter.library.user.service.AdminService;
import com.walter.library.user.service.AdminService.AuditEntry;
import com.walter.library.user.service.AdminService.UserView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.web.bind.annotation.*;

import static com.walter.library.security.SecurityConfig.userId;

@RestController
@RequestMapping("/api/v1")
class AdminController {
    private final AdminService admin;

    AdminController(AdminService admin) {
        this.admin = admin;
    }

    @Operation(summary = "Comprobar la conexión con PostgreSQL", tags = "Estado")
    @GetMapping("/health")
    Map<String, String> health() {
        return admin.health();
    }

    @Operation(summary = "Listar cuentas de usuario", tags = "Administración")
    @GetMapping("/admin/users")
    Pages<UserView> users(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return admin.users(page, size);
    }

    @Operation(summary = "Habilitar o deshabilitar una cuenta", tags = "Administración")
    @PatchMapping("/admin/users/{id}")
    UserView enable(JwtAuthenticationToken actor, @PathVariable long id, @Valid @RequestBody Enabled body) {
        return admin.enable(userId(actor), id, body.enabled());
    }

    @Operation(summary = "Consultar la auditoría", tags = "Administración")
    @GetMapping("/admin/audit")
    Pages<AuditEntry> audit(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return admin.audit(page, size);
    }

    @Operation(summary = "Consultar estadísticas de la biblioteca", tags = "Administración")
    @GetMapping("/admin/statistics")
    Map<String, Long> stats() {
        return admin.stats();
    }

    record Enabled(@NotNull Boolean enabled) {}
}
