package com.walter.library.common;

import java.util.List;

public record Pages<T>(List<T> items, int page, int size, boolean hasNext) {
    public static int offset(int page, int size) {
        if (page < 0 || page > 10_000 || size < 1 || size > 100) {
            throw ApiError.badRequest("Usa page entre 0 y 10000 y size entre 1 y 100");
        }
        return page * size;
    }

    public static <T> Pages<T> of(List<T> items, int page, int size) {
        return new Pages<>(items.subList(0, Math.min(size, items.size())), page, size, items.size() > size);
    }
}
