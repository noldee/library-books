package com.walter.library.notification;

import java.net.URI;
import java.sql.Timestamp;
import java.time.Instant;

import com.walter.library.security.Tokens;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class NotificationOutbox {
    private final JdbcClient jdbc;
    private final NotificationCipher cipher;
    private final URI frontend;

    public NotificationOutbox(JdbcClient jdbc, NotificationCipher cipher,
                              @Value("${library.frontend-url}") URI frontend) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.frontend = frontend;
    }

    public void enqueue(long user, Long loan, String type, String key, String subject, String message, String path) {
        enqueue(user, loan, type, key, subject, message, path, null, null);
    }

    public void reminder(long user, long loan, String key, String message, Instant expiration) {
        enqueue(user, loan, "LOAN_REMINDER", key, "Tu préstamo vence pronto", message,
            "/loans/" + loan, null, expiration);
    }

    public void discardLoanAlerts(long loan) {
        jdbc.sql("""
            UPDATE notifications SET status='FAILED',body=NULL,lease=NULL
            WHERE loan_id=? AND status='PENDING' AND type IN ('LOAN_OVERDUE','LOAN_REMINDER')
            """).param(loan).update();
    }

    public void account(long user, String type, String token, Instant expiration) {
        boolean verification = type.equals("VERIFY");
        enqueue(user, null, type, type + ":" + Tokens.hash(token),
            verification ? "Verifica tu correo" : "Restablece tu contraseña",
            verification ? "Confirma tu correo para activar el acceso a los préstamos." :
                "Abre el enlace para elegir una contraseña nueva.",
            verification ? "/verify-email" : "/reset-password", token, expiration);
    }

    private void enqueue(long user, Long loan, String type, String key, String subject, String message,
                         String path, String token, Instant expiration) {
        String url = UriComponentsBuilder.fromUri(frontend).replacePath(path)
            .replaceQuery(null).fragment(token == null ? null : "token=" + token).build().toUriString();
        String name = jdbc.sql("SELECT name FROM users WHERE id=?").param(user).query(String.class).single();
        String button = "LOAN_OVERDUE".equals(type) ? "Solicitar renovación" : "Abrir SuperLibrary";
        String body = """
            <!doctype html><html lang="es"><body style="font:16px system-ui;color:#20232b">
            <main style="max-width:560px;margin:32px auto;padding:24px;border:1px solid #ddd;border-radius:12px">
              <h1 style="font-size:24px">%s</h1><p>Hola, %s:</p><p>%s</p>
              <p><a style="display:inline-block;padding:12px 18px;background:#24346b;color:white;border-radius:6px"
                 href="%s">%s</a></p>
              <p style="color:#555">SuperLibrary · Biblioteca Digital</p>
            </main></body></html>
            """.formatted(HtmlUtils.htmlEscape(subject), HtmlUtils.htmlEscape(name), HtmlUtils.htmlEscape(message),
                HtmlUtils.htmlEscape(url), button);
        jdbc.sql("""
            INSERT INTO notifications(user_id,loan_id,type,dedupe_key,subject,body,expires_at)
            VALUES (?,?,?,?,?,?,?) ON CONFLICT (dedupe_key) DO NOTHING
            """).param(1, user).param(2, loan).param(3, type).param(4, key).param(5, subject)
            .param(6, cipher.seal(body)).param(7, expiration == null ? null : Timestamp.from(expiration)).update();
    }
}
