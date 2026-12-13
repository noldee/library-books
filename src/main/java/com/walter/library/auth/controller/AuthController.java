package com.walter.library.auth.controller;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import com.walter.library.common.ApiError;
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
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
class AuthController {
    private static final String COOKIE = "sl_refresh";
    private final AuthService auth;
    private final RateLimiter limits;
    private final boolean secure;

    private final boolean mailConfigured;

    AuthController(AuthService auth, RateLimiter limits, @Value("${library.secure-cookies}") boolean secure,
                   @Value("${library.resend-key}") String key, @Value("${library.resend-from}") String sender) {
        this.mailConfigured = !key.isBlank() && !sender.isBlank();
        this.auth = auth;
        this.limits = limits;
        this.secure = secure;
    }

    @GetMapping("/csrf")
    Map<String, String> csrf(CsrfToken token, HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        return Map.of("token", token.getToken(), "headerName", token.getHeaderName());
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void register(@Valid @RequestBody RegisterRequest payload, HttpServletRequest request) {
        requireMail();
        limits.check("register-ip", request.getRemoteAddr(), 10);
        auth.register(payload);
    }

    @PostMapping("/login")
    Access login(@Valid @RequestBody Credentials payload, HttpServletRequest request, HttpServletResponse response) {
        limitAccount("login", payload.email(), request, 10);
        return session(auth.login(payload.email(), payload.password()), response);
    }

    @PostMapping("/refresh")
    Access refresh(@CookieValue(value = COOKIE, required = false) String cookie, HttpServletRequest request,
                   HttpServletResponse response) {
        limits.check("refresh-ip", request.getRemoteAddr(), 120);
        var session = auth.refresh(cookie);
        if (session == null) {
            setCookie(response, "", Duration.ZERO);
            throw AuthService.unauthorized();
        }
        return session(session, response);
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(@CookieValue(value = COOKIE, required = false) String cookie, HttpServletResponse response) {
        auth.logout(cookie);
        setCookie(response, "", Duration.ZERO);
    }

    @PostMapping("/verify-email")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void verify(@Valid @RequestBody Link payload, HttpServletRequest request) {
        limits.check("verify-ip", request.getRemoteAddr(), 25);
        auth.verify(payload.token());
    }

    @PostMapping("/resend-verification")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void resendVerification(@Valid @RequestBody EmailAddress payload, HttpServletRequest request) {
        requireMail();
        limitAccount("verify-resend", payload.email(), request, 4);
        auth.requestAccountToken(payload.email(), "VERIFY");
    }

    @PostMapping("/forgot-password")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void forgot(@Valid @RequestBody EmailAddress payload, HttpServletRequest request) {
        requireMail();
        limitAccount("forgot", payload.email(), request, 4);
        auth.requestAccountToken(payload.email(), "RESET");
    }

    @PostMapping("/reset-password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void reset(@Valid @RequestBody Reset payload, HttpServletRequest request) {
        limits.check("reset-ip", request.getRemoteAddr(), 20);
        auth.reset(payload.token(), payload.password());
    }

    private void requireMail() {
        if (!mailConfigured) {
            throw new ApiError(HttpStatus.SERVICE_UNAVAILABLE,
                "El servicio de correo no está configurado. Contacta con la biblioteca.");
        }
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
