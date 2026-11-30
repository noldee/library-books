package com.walter.library.reservation;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;

import com.walter.library.book.BookStore;
import com.walter.library.catalog.CatalogBook;
import com.walter.library.common.ApiError;
import com.walter.library.common.Pages;
import com.walter.library.loan.LoanService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class Reservations {
    private final JdbcClient jdbc;
    private final BookStore books;
    private final LoanService loans;

    Reservations(JdbcClient jdbc, BookStore books, LoanService loans) {
        this.jdbc = jdbc;
        this.books = books;
        this.loans = loans;
    }

    @Transactional
    Reservation reserve(long user, CatalogBook catalog) {
        loans.lockReader(user, true);
        if (loans.countOpen(user) < 5) {
            throw ApiError.conflict("Tienes espacio para solicitar el préstamo directamente");
        }
        if (!catalog.fullTextAvailable()) {
            throw ApiError.conflict("El contenido no está autorizado para préstamo");
        }
        var book = books.saveReference(catalog);
        if (loans.hasBook(user, book, 0) || jdbc.sql("""
            SELECT EXISTS(SELECT 1 FROM reservations r JOIN books b ON b.id=r.book_id
                WHERE r.user_id=? AND r.status='WAITING' AND (r.edition_key=? OR b.isbn=CAST(? AS text)))
            """).param(1, user).param(2, book.editionKey()).param(3, book.isbn()).query(Boolean.class).single()) {
            throw ApiError.conflict("Ya tienes un préstamo o reserva de este libro");
        }
        return jdbc.sql("""
            INSERT INTO reservations(user_id,book_id,edition_key) VALUES (?,?,?) RETURNING *
            """).params(user, book.id(), book.editionKey()).query(Reservations::map).single();
    }

    Pages<Reservation> list(long user, int page, int size) {
        int offset = Pages.offset(page, size);
        return Pages.of(jdbc.sql("SELECT * FROM reservations WHERE user_id=? ORDER BY id DESC LIMIT ? OFFSET ?")
            .params(user, size + 1, offset).query(Reservations::map).list(), page, size);
    }

    @Transactional
    void cancel(long user, long id) {
        loans.lockReader(user, false);
        String status = jdbc.sql("SELECT status FROM reservations WHERE id=? AND user_id=?")
            .params(id, user).query(String.class).optional().orElseThrow(ApiError::missing);
        if (!status.equals("WAITING")) {
            throw ApiError.conflict("La reserva ya fue resuelta");
        }
        jdbc.sql("UPDATE reservations SET status='CANCELLED' WHERE id=?").param(id).update();
    }

    private static Reservation map(ResultSet rs, int row) throws SQLException {
        return new Reservation(rs.getLong("id"), rs.getLong("book_id"), rs.getString("status"),
            rs.getTimestamp("created_at").toInstant());
    }

    record Reservation(long id, long bookId, String status, Instant createdAt) {}
}
