package com.walter.library.request;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;

import com.walter.library.audit.AuditLog;
import com.walter.library.book.BookStore;
import com.walter.library.catalog.CatalogBook;
import com.walter.library.catalog.CatalogService;
import com.walter.library.common.ApiError;
import com.walter.library.common.Pages;
import com.walter.library.loan.LoanService;
import com.walter.library.loan.LoanService.Dates;
import com.walter.library.notification.NotificationOutbox;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LoanRequests {
    private final JdbcClient jdbc;
    private final LoanService loans;
    private final BookStore books;
    private final CatalogService catalog;
    private final AuditLog audit;
    private final NotificationOutbox outbox;

    public LoanRequests(JdbcClient jdbc, LoanService loans, BookStore books, CatalogService catalog,
                        AuditLog audit, NotificationOutbox outbox) {
        this.jdbc = jdbc;
        this.loans = loans;
        this.books = books;
        this.catalog = catalog;
        this.audit = audit;
        this.outbox = outbox;
    }

    @Transactional
    public Request request(long user, long loanId, String reason, CatalogBook replacement) {
        loans.lockReader(user, true);
        var loan = loans.ownedLocked(user, loanId);
        LoanService.requireOpen(loan);
        Long replacementId = null;
        if (replacement != null) {
            var book = books.saveReference(replacement);
            if (!replacement.fullTextAvailable() || loans.hasBook(user, book, 0)) {
                throw ApiError.conflict("El libro de reemplazo debe estar autorizado y ser diferente de los préstamos actuales");
            }
            replacementId = book.id();
        }
        long id = jdbc.sql("""
            INSERT INTO loan_requests(loan_id,type,reason,replacement_book_id)
            VALUES (?,?,?,?) RETURNING id
            """).param(1, loanId).param(2, replacement == null ? "RENEW" : "CHANGE").param(3, reason.strip())
            .param(4, replacementId).query(Long.class).single();
        return get(id, false);
    }

    public Pages<Request> list(Long user, int page, int size) {
        int offset = Pages.offset(page, size);
        return Pages.of(jdbc.sql("""
            SELECT r.* FROM loan_requests r JOIN loans l ON l.id=r.loan_id
            WHERE CAST(? AS bigint) IS NULL OR l.user_id=? ORDER BY r.id DESC LIMIT ? OFFSET ?
            """).param(1, user).param(2, user).param(3, size + 1).param(4, offset)
            .query(LoanRequests::map).list(), page, size);
    }

    public void validateReplacement(long id) {
        Request request = get(id, false);
        if (request.replacementBookId() != null) {
            var book = books.get(request.replacementBookId());
            if (!catalog.detail(book.provider(), book.externalId()).fullTextAvailable()) {
                throw ApiError.conflict("El contenido del libro de reemplazo ya no está autorizado");
            }
        }
    }

    @Transactional
    public Request resolve(long admin, long id, boolean approved, String response, Instant deadline) {
        var loan = loans.lockLoanForAdmin(get(id, false).loanId(), approved);
        Request request = get(id, true);
        if (!"PENDING".equals(request.status())) {
            throw ApiError.conflict("La solicitud ya fue resuelta");
        }
        long resultingLoan = loan.id();
        if (approved) {
            LoanService.requireOpen(loan);
            if ("RENEW".equals(request.type())) {
                if (deadline == null || !deadline.isAfter(loan.dueDate())) {
                    throw ApiError.badRequest("La renovación debe extender el vencimiento anterior");
                }
                loans.updateDates(loan, LoanService.validDates(new Dates(loan.startDate(), deadline), loan.startDate()));
            } else {
                resultingLoan = loans.replace(loan, books.get(request.replacementBookId()), new Dates(null, deadline)).id();
            }
        }
        String status = approved ? "APPROVED" : "REJECTED";
        jdbc.sql("""
            UPDATE loan_requests SET status=?,admin_response=?,resolved_by=?,resolved_at=now() WHERE id=?
            """).params(status, response.strip(), admin, id).update();
        String type = request.type() + "_" + status;
        String subject = ("RENEW".equals(request.type()) ? "Renovación " : "Cambio de libro ")
            + (approved ? "aprobado" : "rechazado");
        audit.record(admin, type, id);
        outbox.enqueue(loan.userId(), resultingLoan, type, type + ":" + id,
            subject, response, "/loans/" + resultingLoan);
        return get(id, false);
    }

    private Request get(long id, boolean lock) {
        return jdbc.sql("SELECT * FROM loan_requests WHERE id=?" + (lock ? " FOR UPDATE" : ""))
            .param(id).query(LoanRequests::map).optional().orElseThrow(ApiError::missing);
    }

    private static Request map(ResultSet rs, int row) throws SQLException {
        var resolved = rs.getTimestamp("resolved_at");
        return new Request(rs.getLong("id"),rs.getLong("loan_id"),rs.getString("type"),
            rs.getObject("replacement_book_id", Long.class),rs.getString("reason"),rs.getString("status"),
            rs.getString("admin_response"),rs.getObject("resolved_by", Long.class),
            rs.getTimestamp("created_at").toInstant(), resolved == null ? null : resolved.toInstant());
    }

    public record Request(long id, long loanId, String type, Long replacementBookId, String reason, String status,
                          String adminResponse, Long resolvedBy, Instant createdAt, Instant resolvedAt) {}
}
