package com.walter.library.notification;

import java.time.Instant;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(name = "library.jobs-enabled", havingValue = "true", matchIfMissing = true)
class LibraryJobs {
    private final JdbcClient jdbc;
    private final NotificationOutbox outbox;
    private final NotificationDelivery delivery;

    LibraryJobs(JdbcClient jdbc, NotificationOutbox outbox, NotificationDelivery delivery) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.delivery = delivery;
    }

    @Scheduled(fixedDelayString = "${library.loan-job-delay:60000}")
    @Transactional
    void updateLoans() {
        jdbc.sql("""
            WITH due AS (
                SELECT id FROM loans WHERE status='ACTIVE' AND due_date<=now()
                ORDER BY due_date LIMIT 100 FOR UPDATE SKIP LOCKED
            )
            UPDATE loans l SET status='OVERDUE',updated_at=now() FROM due, books b
            WHERE l.id=due.id AND b.id=l.book_id
            RETURNING l.id,l.user_id,l.due_date,b.title
            """).query(LibraryJobs::event).list().forEach(loan ->
                outbox.enqueue(loan.user(), loan.id(), "LOAN_OVERDUE", key("overdue", loan),
                    "Tu préstamo digital ha vencido",
                    "Tu préstamo de «" + loan.title() + "» venció el " + loan.due() +
                        ". Puedes solicitar una renovación en SuperLibrary.",
                    "/loans/" + loan.id() + "/renew"));
        jdbc.sql("""
            SELECT l.id,l.user_id,l.due_date,b.title FROM loans l JOIN books b ON b.id=l.book_id
            WHERE l.status='ACTIVE' AND l.start_date<=now() AND l.due_date>now()
              AND l.due_date<=now()+interval '24 hours'
              AND NOT EXISTS (SELECT 1 FROM notifications n
                  WHERE n.loan_id=l.id AND n.type='LOAN_REMINDER'
                      AND n.dedupe_key='reminder:'||l.id||':'||(extract(epoch from l.due_date)*1000000)::bigint)
            ORDER BY l.due_date LIMIT 100 FOR UPDATE OF l SKIP LOCKED
            """).query(LibraryJobs::event).list().forEach(loan ->
                outbox.reminder(loan.user(), loan.id(), key("reminder", loan),
                    "El plazo para leer «" + loan.title() + "» termina el " + loan.due() + ".", loan.due()));
    }

    @Scheduled(fixedDelayString = "${library.email-job-delay:30000}")
    void sendNotifications() {
        delivery.deliver();
    }

    @Scheduled(fixedDelayString = "${library.cleanup-job-delay:3600000}")
    @Transactional
    void cleanup() {
        jdbc.sql("DELETE FROM account_tokens WHERE expires_at<=now()").update();
        jdbc.sql("DELETE FROM auth_sessions WHERE expires_at<=now() OR revoked_at<now()-interval '1 day'").update();
        jdbc.sql("DELETE FROM rate_limits WHERE bucket<extract(epoch from now())/900-8").update();
        jdbc.sql("""
            UPDATE notifications SET status='FAILED',body=NULL,lease=NULL
            WHERE status IN ('PENDING','SENDING') AND
                (expires_at<=now() OR delivery_started_at<=now()-interval '23 hours')
            """).update();
    }

    private static LoanEvent event(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new LoanEvent(rs.getLong("id"), rs.getLong("user_id"), rs.getString("title"),
            rs.getTimestamp("due_date").toInstant());
    }

    private static String key(String action, LoanEvent event) {
        long micros = event.due().getEpochSecond() * 1_000_000L + event.due().getNano() / 1000;
        return action + ":" + event.id() + ":" + micros;
    }

    private record LoanEvent(long id, long user, String title, Instant due) {}
}
