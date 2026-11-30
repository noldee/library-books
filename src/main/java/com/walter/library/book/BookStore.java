package com.walter.library.book;

import com.walter.library.catalog.BookIdentity;
import com.walter.library.catalog.CatalogBook;
import com.walter.library.catalog.Provider;
import com.walter.library.common.ApiError;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class BookStore {
    private final JdbcClient jdbc;

    public BookStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Book saveReference(CatalogBook book) {
        return jdbc.sql("""
            INSERT INTO books(provider,external_id,isbn,title,author,cover_url,edition_key)
            VALUES (?,?,?,?,?,?,?) ON CONFLICT (provider,external_id) DO UPDATE
            SET title=excluded.title, author=excluded.author, cover_url=excluded.cover_url,
                isbn=coalesce(books.isbn,excluded.isbn)
            RETURNING id,provider,external_id,isbn,title,author,cover_url,edition_key
            """).param(1, book.provider().name()).param(2, book.externalId()).param(3, book.isbn())
            .param(4, book.title()).param(5, book.author()).param(6, book.coverUrl()).param(7, BookIdentity.key(book))
            .query(Book.class).single();
    }

    public Book get(long id) {
        return jdbc.sql("SELECT * FROM books WHERE id=?").param(id).query(Book.class).optional()
            .orElseThrow(ApiError::missing);
    }

    public record Book(long id, Provider provider, String externalId, String isbn, String title,
                       String author, String coverUrl, String editionKey) {}
}
