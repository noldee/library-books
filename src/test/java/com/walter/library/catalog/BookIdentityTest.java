package com.walter.library.catalog;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BookIdentityTest {
    @Test
    void validatesAndNormalizesIsbns() {
        assertEquals("9780132350884", BookIdentity.isbn("0-13-235088-2"));
        assertEquals("9780132350884", BookIdentity.isbn("978-0-13-235088-4"));
        assertNull(BookIdentity.isbn("9780132350880"));
        assertNull(BookIdentity.isbn("0-13-235088-1"));
    }

    @Test
    void groupsEquivalentCatalogReferences() {
        var a = new CatalogBook(Provider.OPEN_LIBRARY, "OL9W", null, "Émile.", "Jean-Jacques Rousseau",
            null, null, null, false);
        var b = new CatalogBook(Provider.GUTENDEX, "1", null, "Emile", "Jean Jacques Rousseau",
            null, null, null, true);
        assertEquals(BookIdentity.key(a), BookIdentity.key(b));
    }
}
