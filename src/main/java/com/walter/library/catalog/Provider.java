package com.walter.library.catalog;

import java.util.Locale;

import com.walter.library.common.ApiError;

public enum Provider {
    OPEN_LIBRARY, GUTENDEX;

    public static Provider parse(String value) {
        try {
            return valueOf(value.replace('-', '_').toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException error) {
            throw ApiError.badRequest("Proveedor desconocido");
        }
    }
}
