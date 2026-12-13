package com.walter.library.security;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
public class SecurityConfig {
    private static final String AUTH = "/api/v1/auth/";

    @Bean
    PasswordEncoder passwords() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    JwtDecoder decoder(Tokens tokens) {
        var decoder = NimbusJwtDecoder.withSecretKey(tokens.key()).macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(Tokens.ISSUER));
        return decoder;
    }

    @Bean
    UrlBasedCorsConfigurationSource cors(@Value("${library.frontend-url}") URI frontend) {
        if (frontend.getHost() == null || !List.of("http", "https").contains(frontend.getScheme())
            || frontend.getUserInfo() != null || frontend.getRawQuery() != null || frontend.getRawFragment() != null
            || !List.of("", "/").contains(frontend.getPath())) {
            throw new IllegalArgumentException("FRONTEND_URL debe ser una URL HTTP o HTTPS válida");
        }
        var cors = new CorsConfiguration();
        cors.setAllowedOrigins(List.of(frontend.getScheme() + "://" + frontend.getRawAuthority()));
        cors.setAllowedMethods(List.of("GET", "POST", "PATCH", "DELETE", "OPTIONS"));
        cors.setAllowedHeaders(List.of("Authorization", "Content-Type", "X-XSRF-TOKEN"));
        cors.setAllowCredentials(true);
        cors.setMaxAge(600L);
        var source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", cors);
        return source;
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, Environment environment, JdbcClient jdbc, UrlBasedCorsConfigurationSource cors,
                                 @Value("${library.secure-cookies}") boolean secure) throws Exception {
        var csrf = new CookieCsrfTokenRepository();
        csrf.setCookieCustomizer(cookie -> cookie.httpOnly(true).secure(secure).sameSite("Strict").path(AUTH));
        return http
            .cors(config -> config.configurationSource(cors))
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .requestCache(cache -> cache.disable())
            .csrf(config -> config.csrfTokenRepository(csrf)
                .requireCsrfProtectionMatcher(request -> "POST".equals(request.getMethod())
                    && List.of(AUTH + "refresh", AUTH + "logout").contains(request.getRequestURI().substring(request.getContextPath().length()))))
            .authorizeHttpRequests(auth -> {
                if (environment.matchesProfiles("dev")) {
                    auth.requestMatchers(HttpMethod.GET, "/swagger-ui.html", "/swagger-ui/**",
                        "/v3/api-docs", "/v3/api-docs/**", "/v3/api-docs.yaml").permitAll();
                }
                auth
                    .requestMatchers(HttpMethod.GET, AUTH + "csrf", "/api/v1/health").permitAll()
                    .requestMatchers(HttpMethod.POST, AUTH + "register", AUTH + "login", AUTH + "refresh",
                        AUTH + "logout", AUTH + "verify-email", AUTH + "resend-verification", AUTH + "forgot-password", AUTH + "reset-password")
                    .permitAll()
                    .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                    .requestMatchers("/api/v1/loans/**", "/api/v1/reservations/**", "/api/v1/conversations/**")
                    .hasRole("READER")
                    .anyRequest().authenticated();
            })
            .oauth2ResourceServer(server -> server.jwt(jwt -> jwt.jwtAuthenticationConverter(token -> {
                long user;
                UUID session;
                try {
                    user = Long.parseLong(token.getSubject());
                    session = UUID.fromString(token.getClaimAsString("sid"));
                } catch (IllegalArgumentException | NullPointerException error) {
                    throw new OAuth2AuthenticationException("invalid_token");
                }
                String role = jdbc.sql("""
                    SELECT u.role FROM users u JOIN auth_sessions s ON u.id=s.user_id
                    WHERE u.id=? AND u.enabled AND s.id=? AND s.revoked_at IS NULL AND s.expires_at>now()
                    """).params(user, session).query(String.class).optional()
                    .orElseThrow(() -> new OAuth2AuthenticationException("invalid_token"));
                return new JwtAuthenticationToken(token, List.of(new SimpleGrantedAuthority("ROLE_" + role)));
            }))).build();
    }

    public static long userId(JwtAuthenticationToken token) {
        return Long.parseLong(token.getName());
    }
}
