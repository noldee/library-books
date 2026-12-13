package com.walter.library.notification;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
class NotificationDelivery {
    private static final Logger LOG = LoggerFactory.getLogger(NotificationDelivery.class);
    private final JdbcClient jdbc;
    private final NotificationCipher cipher;
    private final JsonMapper json;
    private final URI endpoint;
    private final String apiKey;
    private final String sender;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    NotificationDelivery(JdbcClient jdbc, NotificationCipher cipher, JsonMapper json,
                         @Value("${library.resend-url:https://api.resend.com/emails}") URI endpoint,
                         @Value("${library.resend-key}") String apiKey,
                         @Value("${library.resend-from}") String sender) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.json = json;
        this.endpoint = endpoint;
        this.apiKey = apiKey.strip();
        this.sender = sender.strip();
    }

    void deliver() {
        if (apiKey.isBlank()) {
            return;
        }
        for (int i = 0; i < 15; i++) {
            var item = claim();
            if (item == null) {
                return;
            }
            Result result = send(item);
            complete(item, result);
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
        }
    }

    private Delivery claim() {
        UUID lease = UUID.randomUUID();
        return jdbc.sql("""
            WITH candidate AS (
                SELECT n.id FROM notifications n JOIN users u ON u.id=n.user_id
                WHERE n.status IN ('PENDING','SENDING') AND n.next_attempt_at<=now()
                  AND (n.expires_at IS NULL OR n.expires_at>now()) AND u.enabled
                  AND (n.delivery_started_at IS NULL OR n.delivery_started_at>now()-interval '23 hours')
                ORDER BY n.next_attempt_at,n.id FOR UPDATE OF n SKIP LOCKED LIMIT 1
            )
            UPDATE notifications n SET status='SENDING',next_attempt_at=now()+interval '3 minutes',lease=?,
                retry_count=n.retry_count+1,delivery_started_at=coalesce(n.delivery_started_at,now())
            FROM candidate, users u WHERE n.id=candidate.id AND u.id=n.user_id
            RETURNING n.id,n.delivery_key,n.subject,n.body,n.retry_count,u.email
            """).param(lease).query((rs, row) -> new Delivery(rs.getLong("id"), lease, rs.getObject("delivery_key", UUID.class),
                rs.getString("subject"), rs.getString("body"), rs.getInt("retry_count"), rs.getString("email")))
            .optional().orElse(null);
    }

    private Result send(Delivery item) {
        try {
            String payload = json.writeValueAsString(Map.of("from", sender, "to", List.of(item.email()),
                "subject", item.subject(), "html", cipher.open(item.body())));
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(6))
                .header("User-Agent", "SuperLibrary/1.0")
                .header("Authorization", "Bearer " + apiKey).header("Content-Type", "application/json")
                .header("Idempotency-Key", "superlibrary/" + item.key())
                .POST(HttpRequest.BodyPublishers.ofString(payload)).build();
            int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status >= 200 && status < 300) {
                return Result.SENT;
            }
            LOG.warn("Resend respondió HTTP {} para la notificación {}", status, item.id());
            return status == 429 || status == 409 || status >= 500 ? Result.RETRY : Result.FAILED;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return Result.RETRY;
        } catch (java.io.IOException error) {
            LOG.warn("Error de transporte al enviar la notificación {}", item.id());
            return Result.RETRY;
        } catch (RuntimeException error) {
            LOG.warn("Error al preparar la notificación {}", item.id());
            return Result.FAILED;
        }
    }

    private void complete(Delivery item, Result result) {
        boolean retry = result == Result.RETRY && item.attempt() < 6;
        boolean sent = result == Result.SENT;
        int delay = Math.min(1800, 30 * (1 << Math.min(item.attempt(), 6)));
        jdbc.sql("""
            UPDATE notifications SET status=?,sent_at=CASE WHEN ? THEN now() ELSE NULL END,
                body=CASE WHEN ? THEN body ELSE NULL END,
                next_attempt_at=now()+(? * interval '1 second'),lease=NULL
            WHERE id=? AND lease=?
            """).params(sent ? "SENT" : retry ? "PENDING" : "FAILED", sent, retry, delay, item.id(), item.lease())
            .update();
    }

    private enum Result { SENT, RETRY, FAILED }
    private record Delivery(long id, UUID lease, UUID key, String subject, String body, int attempt, String email) {}
}
