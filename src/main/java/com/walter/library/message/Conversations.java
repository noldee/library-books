package com.walter.library.message;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;

import com.walter.library.audit.AuditLog;
import com.walter.library.common.ApiError;
import com.walter.library.common.Pages;
import com.walter.library.notification.NotificationOutbox;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class Conversations {
    private final JdbcClient jdbc;
    private final NotificationOutbox outbox;
    private final AuditLog audit;

    Conversations(JdbcClient jdbc, NotificationOutbox outbox, AuditLog audit) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.audit = audit;
    }

    @Transactional
    Conversation bonus(long admin, long reader, String content, boolean email) {
        Conversation thread = jdbc.sql("""
            INSERT INTO conversations(user_id,subject)
            SELECT id,'Un mensaje de tu biblioteca' FROM users
            WHERE id=? AND enabled AND email_verified AND role='READER' RETURNING *
            """).param(reader).query(Conversations::conversation).optional().orElseThrow(ApiError::missing);
        Message message = insertMessage(thread.id(), admin, content.strip());
        audit.record(admin, "BONUS_SENT", thread.id());
        if (email) {
            outbox.enqueue(reader, null, "BONUS", "bonus:" + message.id(), thread.subject(),
                content.strip(), "/conversations/" + thread.id());
        }
        return thread;
    }

    @Transactional
    Conversation open(long reader, String subject, String content) {
        Conversation conversation = jdbc.sql("INSERT INTO conversations(user_id,subject) VALUES (?,?) RETURNING *")
            .params(reader, subject.strip()).query(Conversations::conversation).single();
        insertMessage(conversation.id(), reader, content);
        return conversation;
    }

    Pages<Conversation> list(Long reader, int page, int size) {
        int offset = Pages.offset(page, size);
        return Pages.of(jdbc.sql("""
            SELECT * FROM conversations WHERE CAST(? AS bigint) IS NULL OR user_id=?
            ORDER BY id DESC LIMIT ? OFFSET ?
            """).param(1, reader).param(2, reader).param(3, size + 1).param(4, offset)
            .query(Conversations::conversation).list(), page, size);
    }

    Conversation conversation(long id, Long reader, boolean lock) {
        return jdbc.sql("""
            SELECT * FROM conversations WHERE id=? AND (CAST(? AS bigint) IS NULL OR user_id=?)
            """ + (lock ? " FOR UPDATE" : "")).param(1, id).param(2, reader).param(3, reader)
            .query(Conversations::conversation).optional().orElseThrow(ApiError::missing);
    }

    Pages<Message> messages(long id, Long reader, int page, int size) {
        conversation(id, reader, false);
        int offset = Pages.offset(page, size);
        return Pages.of(jdbc.sql("SELECT * FROM messages WHERE conversation_id=? ORDER BY id LIMIT ? OFFSET ?")
            .params(id, size + 1, offset).query(Conversations::message).list(), page, size);
    }

    @Transactional
    Message reply(long actor, long id, boolean admin, String content) {
        Conversation conversation = conversation(id, admin ? null : actor, true);
        if (conversation.status() == Status.CLOSED || conversation.status() == Status.RESOLVED) {
            throw ApiError.conflict("La conversación ya fue resuelta");
        }
        Message reply = insertMessage(id, actor, content);
        if (admin) {
            jdbc.sql("UPDATE conversations SET status='IN_PROGRESS' WHERE id=? AND status='OPEN'").param(id).update();
            audit.record(actor, "CONVERSATION_REPLIED", id);
            outbox.enqueue(conversation.userId(), null, "ADMIN_REPLY", "message:" + reply.id(),
                "Tienes una respuesta de SuperLibrary", conversation.subject(), "/conversations/" + id);
        }
        return reply;
    }

    @Transactional
    Conversation status(long actor, long id, Status status) {
        Conversation current = conversation(id, null, true);
        if (current.status() == Status.CLOSED && status != Status.CLOSED) {
            throw ApiError.conflict("La conversación está cerrada");
        }
        audit.record(actor, "CONVERSATION_" + status.name(), id);
        return jdbc.sql("UPDATE conversations SET status=? WHERE id=? RETURNING *")
            .params(status.name(), id).query(Conversations::conversation).single();
    }

    @Transactional
    void acknowledge(long id, long actor, boolean admin, long throughMessage) {
        Conversation conversation = conversation(id, admin ? null : actor, false);
        jdbc.sql("""
            UPDATE messages SET read_at=now() WHERE conversation_id=? AND id<=? AND read_at IS NULL
            AND (sender_id=?)=?
            """).params(id, throughMessage, conversation.userId(), admin).update();
    }

    private Message insertMessage(long conversation, long actor, String content) {
        return jdbc.sql("INSERT INTO messages(conversation_id,sender_id,content) VALUES (?,?,?) RETURNING *")
            .params(conversation, actor, content.strip()).query(Conversations::message).single();
    }

    private static Conversation conversation(ResultSet rs, int row) throws SQLException {
        return new Conversation(rs.getLong("id"), rs.getLong("user_id"), rs.getString("subject"),
            Status.valueOf(rs.getString("status")), rs.getTimestamp("created_at").toInstant());
    }

    private static Message message(ResultSet rs, int row) throws SQLException {
        var read = rs.getTimestamp("read_at");
        return new Message(rs.getLong("id"), rs.getLong("sender_id"), rs.getString("content"),
            rs.getTimestamp("created_at").toInstant(), read == null ? null : read.toInstant());
    }

    enum Status { OPEN, IN_PROGRESS, RESOLVED, CLOSED }
    record Conversation(long id, long userId, String subject, Status status, Instant createdAt) {}
    record Message(long id, long senderId, String content, Instant createdAt, Instant readAt) {}
}
