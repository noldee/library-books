package com.walter.library.catalog;

import java.text.Normalizer;
import java.util.Locale;

public class BookIdentity {
    private BookIdentity() {}

    public static String isbn(String value) {
        String digits = value.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
        if (digits.matches("[0-9]{9}[0-9X]")) {
            int sum = 0;
            for (int i = 0; i < 10; i++) {
                char digit = digits.charAt(i);
                sum += (10 - i) * (digit == 'X' ? 10 : digit - '0');
            }
            if (sum % 11 != 0) {
                return null;
            }
            String prefix = "978" + digits.substring(0, 9);
            return prefix + checksum(prefix);
        }
        return digits.matches("97[89][0-9]{10}") && checksum(digits.substring(0, 12)) == digits.charAt(12) - '0'
            ? digits : null;
    }

    public static String key(CatalogBook book) {
        String author = normalize(book.author());
        if (author.isBlank()) {
            return book.provider() + ":" + book.externalId();
        }
        return normalize(book.title()) + ":" + author;
    }

    private static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKD).toLowerCase(Locale.ROOT)
            .replaceAll("\\p{M}", "").replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
    }

    private static int checksum(String prefix) {
        int sum = 0;
        for (int i = 0; i < prefix.length(); i++) {
            sum += (prefix.charAt(i) - '0') * (i % 2 == 0 ? 1 : 3);
        }
        return (10 - sum % 10) % 10;
    }
}
