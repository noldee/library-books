package com.walter.library.auth.controller;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import com.walter.library.auth.dto.RegisterRequest;
import com.walter.library.auth.service.AuthService;
import com.walter.library.auth.service.RateLimiter;
import com.walter.library.security.Tokens;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.security.web.csrf.CsrfToken;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
class AuthController {
    private static final String COOKIE = "sl_refresh";
    private final AuthService auth;
    private final RateLimiter limits;
    private final boolean secure;

    AuthController(AuthService auth, RateLimiter limits, @Value("${library.secure-cookies}") boolean secure) {
        this.auth = auth;
        this.limits = limits;
        this.secure = secure;
    }

    @Operation(summary = "Obtener el token CSRF para renovar o cerrar sesión", tags = "Autenticación")
    @GetMapping("/csrf")
    Map<String, String> csrf(@Parameter(hidden = true) CsrfToken token, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return Map.of("token", token.getToken(), "headerName", token.getHeaderName());
    }

    @Operation(summary = "Registrar una cuenta de lector y solicitar la verificación", tags = "Autenticación")
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void register(@Valid @RequestBody RegisterRequest payload, HttpServletRequest request) {
        limits.check("register-ip", request.getRemoteAddr(), 10);
        auth.register(payload);
    }

    @Operation(summary = "Iniciar sesión y recibir el JWT y la cookie de renovación", tags = "Autenticación")
    @PostMapping("/login")
    Access login(@Valid @RequestBody Credentials payload, HttpServletRequest request, HttpServletResponse response) {
        limitAccount("login", payload.email(), request, 10);
        return session(auth.login(payload.email(), payload.password()), response);
    }

    @Operation(summary = "Rotar la cookie de sesión y emitir otro JWT", tags = "Autenticación")
    @PostMapping("/refresh")
    Access refresh(@Parameter(hidden = true) @CookieValue(value = COOKIE, required = false) String cookie, HttpServletRequest request,
                   HttpServletResponse response) {
        limits.check("refresh-ip", request.getRemoteAddr(), 120);
        var session = auth.refresh(cookie);
        if (session == null) {
            setCookie(response, "", Duration.ZERO);
            throw AuthService.unauthorized();
        }
        return session(session, response);
    }

    @Operation(summary = "Cerrar sesión y eliminar la cookie", tags = "Autenticación")
    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(@Parameter(hidden = true) @CookieValue(value = COOKIE, required = false) String cookie, HttpServletResponse response) {
        auth.logout(cookie);
        setCookie(response, "", Duration.ZERO);
    }

    @Operation(summary = "Verificar el correo con el token del enlace", tags = "Autenticación")
    @PostMapping("/verify-email")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void verify(@Valid @RequestBody Link payload, HttpServletRequest request) {
        limits.check("verify-ip", request.getRemoteAddr(), 25);
        auth.verify(payload.token());
    }

    @Operation(summary = "Solicitar otro enlace de verificación", tags = "Autenticación")
    @PostMapping("/resend-verification")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void resendVerification(@Valid @RequestBody EmailAddress payload, HttpServletRequest request) {
        limitAccount("verify-resend", payload.email(), request, 4);
        auth.requestAccountToken(payload.email(), "VERIFY");
    }

    @Operation(summary = "Solicitar un enlace de recuperación", tags = "Autenticación")
    @PostMapping("/forgot-password")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void forgot(@Valid @RequestBody EmailAddress payload, HttpServletRequest request) {
        limitAccount("forgot", payload.email(), request, 4);
        auth.requestAccountToken(payload.email(), "RESET");
    }

    @Operation(summary = "Establecer una contraseña con el token de recuperación", tags = "Autenticación")
    @PostMapping("/reset-password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void reset(@Valid @RequestBody Reset payload, HttpServletRequest request) {
        limits.check("reset-ip", request.getRemoteAddr(), 20);
        auth.reset(payload.token(), payload.password());
    }

    private void limitAccount(String action, String email, HttpServletRequest request, int maximum) {
        limits.check(action + "-ip", request.getRemoteAddr(), maximum * 5);
        limits.check(action, AuthService.email(email), maximum);
    }

    private Access session(AuthService.Session session, HttpServletResponse response) {
        setCookie(response, session.refresh(), Duration.between(Instant.now(), session.expires()));
        return new Access(session.access(), "Bearer", Tokens.ACCESS_SECONDS);
    }

    private void setCookie(HttpServletResponse response, String value, Duration maxAge) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(COOKIE, value)
            .httpOnly(true).secure(secure).sameSite("Strict").path("/api/v1/auth/")
            .maxAge(maxAge.isNegative() ? Duration.ZERO : maxAge).build().toString());
    }

    record EmailAddress(@NotBlank @Email @Size(max = 150) String email) {}
    record Credentials(@NotBlank @Email @Size(max = 150) String email,
                       @NotBlank @Size(max = 72) String password) {}
    record Link(@NotBlank @Size(max = 100) String token) {}
    record Reset(@NotBlank @Size(max = 100) String token, @NotBlank @Size(min = 8, max = 72) String password) {}
    record Access(String accessToken, String tokenType, long expiresIn) {}
}
