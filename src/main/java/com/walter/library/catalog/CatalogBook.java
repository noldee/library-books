package com.walter.library.catalog;

public record CatalogBook(Provider provider, String externalId, String isbn, String title,
                          String author, String coverUrl, String description,
                          String publicationDate, boolean fullTextAvailable) {}
