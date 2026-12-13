package com.walter.library.loan;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;

import com.walter.library.audit.AuditLog;
import com.walter.library.book.BookStore;
import com.walter.library.book.BookStore.Book;
import com.walter.library.catalog.CatalogBook;
import com.walter.library.catalog.CatalogService;
import com.walter.library.catalog.Provider;
import com.walter.library.common.ApiError;
import com.walter.library.common.Pages;
import com.walter.library.notification.NotificationOutbox;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LoanService {
    private static final String VIEW = """
        SELECT l.id,l.user_id,l.book_id,b.title,b.author,b.provider,b.external_id,l.slot,
               CASE WHEN l.status='ACTIVE' AND l.due_date<=now() THEN 'OVERDUE' ELSE l.status END AS status,
               l.start_date,l.due_date,l.returned_at,l.created_at,l.updated_at
        FROM loans l JOIN books b ON b.id=l.book_id
        """;
    private static final Set<LoanStatus> OPEN = Set.of(LoanStatus.ACTIVE, LoanStatus.OVERDUE);
    private final JdbcClient jdbc;
    private final BookStore books;
    private final CatalogService catalog;
    private final NotificationOutbox outbox;
    private final AuditLog audit;

    public LoanService(JdbcClient jdbc, BookStore books, CatalogService catalog,
                       NotificationOutbox outbox, AuditLog audit) {
        this.jdbc = jdbc;
        this.books = books;
        this.catalog = catalog;
        this.outbox = outbox;
        this.audit = audit;
    }

    @Transactional
    public Loan open(long actor, long reader, CatalogBook book, Dates dates) {
        requireAvailable(book);
        lockReader(reader, true);
        Book reference = books.saveReference(book);
        int slot = availableSlot(reader, reference);
        if (dates == null) {
            return insert(reader, reference, slot, LoanStatus.PENDING, null);
        }
        Loan loan = insert(reader, reference, slot, LoanStatus.ACTIVE, validDates(dates, Instant.now()));
        audit.record(actor, "LOAN_CREATED", loan.id());
        notifyLoan(loan, "LOAN_APPROVED", "Préstamo aprobado");
        return loan;
    }

    public Pages<Loan> list(Long user, LoanStatus status, int page, int size) {
        int offset = Pages.offset(page, size);
        return Pages.of(jdbc.sql("""
            SELECT * FROM (%s) AS loan
            WHERE (CAST(? AS bigint) IS NULL OR user_id=?) AND (CAST(? AS text) IS NULL OR status=?)
            ORDER BY id DESC LIMIT ? OFFSET ?
            """.formatted(VIEW))
            .param(1, user).param(2, user).param(3, status == null ? null : status.name())
            .param(4, status == null ? null : status.name()).param(5, size + 1).param(6, offset)
            .query(LoanService::map).list(), page, size);
    }

    public Loan owned(long user, long id) {
        Loan loan = get(id, false);
        if (loan.userId() != user) {
            throw ApiError.missing();
        }
        return loan;
    }

    public String read(long user, long id) {
        Loan loan = owned(user, id);
        requireReadable(loan);
        if (loan.provider() != Provider.GUTENDEX) {
            throw new ApiError(HttpStatus.FORBIDDEN, "El proveedor no autoriza la lectura completa de este libro");
        }
        String text = catalog.readGutenberg(loan.externalId());
        requireReadable(owned(user, id));
        return text;
    }

    @Transactional
    public Loan returnLoan(long user, long id) {
        lockReader(user, false);
        Loan loan = ownedLocked(user, id);
        requireOpen(loan);
        finish(id, LoanStatus.RETURNED);
        audit.record(user, "LOAN_RETURNED", id);
        return get(id, false);
    }

    public void validateAvailability(long id) {
        Loan loan = get(id, false);
        requirePending(loan);
        requireAvailable(catalog.detail(loan.provider(), loan.externalId()));
    }

    private static void requireAvailable(CatalogBook book) {
        if (!book.fullTextAvailable()) {
            throw new ApiError(HttpStatus.FORBIDDEN, "El libro no tiene contenido autorizado para préstamo");
        }
    }

    @Transactional
    public Loan approve(long admin, long id, Dates dates) {
        Loan loan = lockLoanForAdmin(id, true);
        requirePending(loan);
        updateDates(loan, validDates(dates, Instant.now()));
        Loan approved = get(id, false);
        audit.record(admin, "LOAN_APPROVED", id);
        notifyLoan(approved, "LOAN_APPROVED", "Préstamo aprobado");
        return approved;
    }

    @Transactional
    public Loan update(long admin, long id, Dates dates) {
        Loan loan = lockLoanForAdmin(id, true);
        requireOpen(loan);
        updateDates(loan, validDates(dates, loan.startDate()));
        audit.record(admin, "LOAN_DATES_UPDATED", id);
        return get(id, false);
    }

    @Transactional
    public Loan close(long admin, long id, LoanStatus status) {
        Loan loan = lockLoanForAdmin(id, false);
        if (status == LoanStatus.REJECTED || loan.status() == LoanStatus.PENDING) {
            requirePending(loan);
        } else {
            requireOpen(loan);
        }
        finish(id, status);
        String event = "LOAN_" + status;
        audit.record(admin, event, id);
        notifyLoan(loan, event, status == LoanStatus.REJECTED ? "Préstamo rechazado" : "Préstamo cancelado");
        return get(id, false);
    }

    public Loan lockLoanForAdmin(long id, boolean verified) {
        long reader = get(id, false).userId();
        lockReader(reader, verified);
        return get(id, true);
    }

    public Loan ownedLocked(long user, long id) {
        Loan loan = get(id, true);
        if (loan.userId() != user) {
            throw ApiError.missing();
        }
        return loan;
    }

    public void lockReader(long user, boolean verified) {
        var reader = jdbc.sql("SELECT role,enabled,email_verified FROM users WHERE id=? FOR NO KEY UPDATE")
            .param(user).query((rs, row) -> new Reader(rs.getString(1), rs.getBoolean(2), rs.getBoolean(3)))
            .optional().orElseThrow(ApiError::missing);
        if (!"READER".equals(reader.role()) || (verified && (!reader.enabled() || !reader.verified()))) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Se requiere un lector habilitado con correo verificado");
        }
    }

    public boolean hasBook(long user, Book book, long except) {
        return jdbc.sql("""
            SELECT EXISTS(SELECT 1 FROM loans l JOIN books b ON b.id=l.book_id
                WHERE l.user_id=? AND l.slot IS NOT NULL AND l.id<>?
                AND (l.edition_key=? OR b.isbn=CAST(? AS text) OR l.book_id=?))
            """).param(1, user).param(2, except).param(3, book.editionKey())
            .param(4, book.isbn()).param(5, book.id()).query(Boolean.class).single();
    }

    public int countOpen(long reader) {
        return jdbc.sql("SELECT count(*) FROM loans WHERE user_id=? AND slot IS NOT NULL")
            .param(reader).query(Integer.class).single();
    }

    public Loan replace(Loan old, Book book, Dates dates) {
        if (hasBook(old.userId(), book, 0)) {
            throw ApiError.conflict("El lector ya tiene ese libro o una edición equivalente");
        }
        Dates valid = validDates(dates, Instant.now());
        finish(old.id(), LoanStatus.RETURNED);
        return insert(old.userId(), book, old.slot(), LoanStatus.ACTIVE, valid);
    }

    public void updateDates(Loan loan, Dates dates) {
        if (!dates.dueDate().equals(loan.dueDate())) {
            outbox.discardLoanAlerts(loan.id());
        }
        jdbc.sql("""
            UPDATE loans SET start_date=?,due_date=?,status='ACTIVE',updated_at=now()
            WHERE id=?
            """).params(Timestamp.from(dates.startDate()), Timestamp.from(dates.dueDate()), loan.id()).update();
    }

    private int availableSlot(long user, Book book) {
        if (hasBook(user, book, 0)) {
            throw ApiError.conflict("El lector ya solicitó ese libro o una edición equivalente");
        }
        return jdbc.sql("""
            SELECT available.slot FROM generate_series(1, 5) AS available(slot)
            WHERE NOT EXISTS(SELECT 1 FROM loans WHERE user_id=? AND slot=available.slot)
            ORDER BY available.slot LIMIT 1
            """).param(user).query(Integer.class).optional()
            .orElseThrow(() -> ApiError.conflict("El lector ya ocupa sus cinco espacios de préstamo"));
    }

    private Loan insert(long user, Book book, int slot, LoanStatus status, Dates dates) {
        long id = jdbc.sql("""
            INSERT INTO loans(user_id,book_id,edition_key,slot,status,start_date,due_date)
            VALUES (?,?,?,?,?,?,?) RETURNING id
            """).param(1, user).param(2, book.id()).param(3, book.editionKey()).param(4, slot)
            .param(5, status.name()).param(6, dates == null ? null : Timestamp.from(dates.startDate()))
            .param(7, dates == null ? null : Timestamp.from(dates.dueDate())).query(Long.class).single();
        jdbc.sql("""
            UPDATE reservations SET status='FULFILLED'
            WHERE user_id=? AND status='WAITING'
              AND (edition_key=? OR book_id=? OR book_id IN (SELECT id FROM books WHERE isbn=CAST(? AS text)))
            """).param(1, user).param(2, book.editionKey()).param(3, book.id()).param(4, book.isbn()).update();
        return get(id, false);
    }

    private Loan get(long id, boolean lock) {
        return jdbc.sql(VIEW + " WHERE l.id=?" + (lock ? " FOR UPDATE OF l" : ""))
            .param(id).query(LoanService::map).optional().orElseThrow(ApiError::missing);
    }

    private void finish(long id, LoanStatus status) {
        outbox.discardLoanAlerts(id);
        jdbc.sql("""
            UPDATE loans SET status=?,slot=NULL,
                returned_at=CASE WHEN ?='RETURNED' THEN now() ELSE returned_at END,updated_at=now()
            WHERE id=?
            """).params(status.name(), status.name(), id).update();
    }

    private void notifyLoan(Loan loan, String type, String subject) {
        outbox.enqueue(loan.userId(), loan.id(), type, type + ":" + loan.id(), subject,
            subject + ": " + loan.title() + "." + ("LOAN_APPROVED".equals(type) ? " Vence " + loan.dueDate() + "." : ""), "/loans/" + loan.id());
    }

    private static void requireReadable(Loan loan) {
        Instant now = Instant.now();
        if (loan.status() != LoanStatus.ACTIVE || now.isBefore(loan.startDate()) || !now.isBefore(loan.dueDate())) {
            throw new ApiError(HttpStatus.FORBIDDEN, "El préstamo no está vigente");
        }
    }

    private static void requirePending(Loan loan) {
        if (loan.status() != LoanStatus.PENDING) {
            throw ApiError.conflict("La solicitud original ya fue resuelta");
        }
    }

    public static void requireOpen(Loan loan) {
        if (!OPEN.contains(loan.status())) {
            throw ApiError.conflict("El préstamo debe estar activo o vencido");
        }
    }

    public static Dates validDates(Dates dates, Instant defaultStart) {
        Instant start = dates.startDate() == null ? defaultStart : dates.startDate();
        if (dates.dueDate() == null || !dates.dueDate().isAfter(Instant.now())
            || !dates.dueDate().isAfter(start) || dates.dueDate().isAfter(Instant.now().plus(365, ChronoUnit.DAYS))) {
            throw ApiError.badRequest("El vencimiento debe ser posterior al inicio y estar dentro de los próximos 365 días");
        }
        return new Dates(start, dates.dueDate());
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp time = rs.getTimestamp(column);
        return time == null ? null : time.toInstant();
    }

    private static Loan map(ResultSet rs, int row) throws SQLException {
        return new Loan(rs.getLong("id"), rs.getLong("user_id"), rs.getLong("book_id"),
            rs.getString("title"), rs.getString("author"), Provider.valueOf(rs.getString("provider")),
            rs.getString("external_id"), LoanStatus.valueOf(rs.getString("status")),
            rs.getObject("slot", Integer.class), instant(rs, "start_date"), instant(rs, "due_date"),
            instant(rs, "returned_at"), instant(rs, "created_at"), instant(rs, "updated_at"));
    }

    public record Dates(Instant startDate, Instant dueDate) {}
    public record Loan(long id, long userId, long bookId, String title, String author, Provider provider,
                       String externalId, LoanStatus status, @com.fasterxml.jackson.annotation.JsonIgnore Integer slot,
                       Instant startDate, Instant dueDate, Instant returnedAt, Instant createdAt, Instant updatedAt) {}
    private record Reader(String role, boolean enabled, boolean verified) {}
}
