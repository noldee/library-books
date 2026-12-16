package com.walter.library.catalog;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.walter.library.common.ApiError;
import com.walter.library.common.Pages;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class CatalogService {
    private static final int MAX_RESPONSE = 5 * 1024 * 1024;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final JsonMapper json;
    private final URI openLibrary;
    private final URI gutendex;
    private final Set<String> allowedIds;
    private final boolean usPublicDomain;

    public CatalogService(JsonMapper json, @Value("${library.open-library-url}") URI openLibrary,
                          @Value("${library.gutendex-url}") URI gutendex,
                          @Value("${library.gutenberg-allowed-ids}") String allowedIds,
                          @Value("${library.gutenberg-allow-us-public-domain}") boolean usPublicDomain) {
        this.json = json;
        this.openLibrary = openLibrary;
        this.gutendex = gutendex;
        this.allowedIds = Arrays.stream(allowedIds.split(",")).map(String::strip)
            .filter(id -> !id.isEmpty()).collect(Collectors.toUnmodifiableSet());
        if (this.allowedIds.stream().anyMatch(id -> !id.matches("[1-9][0-9]{0,8}"))) {
            throw new IllegalArgumentException("GUTENBERG_ALLOWED_IDS debe contener identificadores numéricos");
        }
        this.usPublicDomain = usPublicDomain;
    }

    public Pages<CatalogBook> search(Provider provider, String query, String field, int page, int size) {
        int offset = Pages.offset(page, size);
        if ((provider == Provider.OPEN_LIBRARY && query.isBlank()) || query.length() > 150 || !List.of("all", "title", "author", "isbn").contains(field)) {
            throw ApiError.badRequest("Indica una búsqueda válida por título, autor o ISBN");
        }
        if (field.equals("isbn")) {
            query = BookIdentity.isbn(query);
            if (query == null) {
                throw ApiError.badRequest("ISBN inválido");
            }
        }
        if (provider == Provider.OPEN_LIBRARY) {
            var builder = UriComponentsBuilder.fromUri(openLibrary).path("/search.json")
                .queryParam("offset", offset).queryParam("limit", size)
                .queryParam("fields", "key,title,author_name,isbn,cover_i,first_publish_year");
            builder.queryParam(field.equals("all") ? "q" : field, "{query}");
            JsonNode result = get(builder.encode().buildAndExpand(query).toUri());
            long count = result.path("numFound").asLong(result.path("num_found").asLong(0));
            return new Pages<>(map(result.path("docs"), this::openSearch), page, size, offset + size < count);
        }
        if (!field.equals("all")) {
            throw ApiError.badRequest("Usa Open Library para filtrar por un campo específico");
        }
        // Gutendex uses fixed pages. Read the relevant provider pages for the requested window.
        int first = offset / 32;
        int last = (offset + size - 1) / 32;
        int count = 0;
        List<CatalogBook> books = new ArrayList<>();
        for (int providerPage = first; providerPage <= last; providerPage++) {
            var search = UriComponentsBuilder.fromUri(gutendex).path("/books/");
            if (!usPublicDomain && !allowedIds.isEmpty() && allowedIds.size() <= 100) {
                search.queryParam("ids", String.join(",", allowedIds));
            }
            if (!query.isBlank()) {
                search.queryParam("search", "{query}");
            }
            URI uri = search.queryParam("page", providerPage + 1)
                .encode().buildAndExpand(query.strip()).toUri();
            JsonNode result = get(uri, true);
            if (result == null) {
                break;
            }
            count = result.path("count").asInt(0);
            List<CatalogBook> batch = map(result.path("results"), this::gutenberg);
            int from = Math.max(0, offset - providerPage * 32);
            int to = Math.min(batch.size(), offset + size - providerPage * 32);
            if (from < to) {
                books.addAll(batch.subList(from, to));
            }
            if (result.path("next").isNull() || (providerPage + 1) * 32 >= count) {
                break;
            }
        }
        return new Pages<>(books, page, size, offset + size < count);
    }

    public CatalogBook detail(Provider provider, String id) {
        if (provider == Provider.GUTENDEX) {
            requireId(id, "[1-9][0-9]{0,8}");
            return gutenberg(get(gutendex.resolve("/books/" + id + "/")));
        }
        requireId(id, "OL[0-9]{1,15}W");
        JsonNode work = get(openLibrary.resolve("/works/" + id + ".json"));
        var edition = get(openLibrary.resolve("/works/" + id + "/editions.json?limit=5")).path("entries");
        String isbn = null;
        String publication = null;
        for (JsonNode entry : edition) {
            if (publication == null) {
                publication = text(entry.path("publish_date"));
            }
            isbn = firstIsbn(entry.path("isbn_13"));
            if (isbn == null) {
                isbn = firstIsbn(entry.path("isbn_10"));
            }
            if (isbn != null) {
                break;
            }
        }
        String author = "";
        for (JsonNode entry : work.path("authors")) {
            String key = entry.path("author").path("key").asText("");
            if (key.matches("/authors/OL[0-9]{1,15}A")) {
                JsonNode person = get(openLibrary.resolve(key + ".json"), true);
                if (person != null) {
                    author = person.path("name").asText("");
                    if (!author.isBlank()) {
                        break;
                    }
                }
            }
        }
        JsonNode description = work.path("description");
        return new CatalogBook(provider, id, isbn, work.path("title").asText("Sin título"),
            author, cover(work.path("covers").path(0).asLong(0)),
            text(description.isObject() ? description.path("value") : description),
            work.path("first_publish_date").asText(publication), false);
    }

    public String readGutenberg(String id) {
        requireId(id, "[1-9][0-9]{0,8}");
        JsonNode book = get(gutendex.resolve("/books/" + id + "/"));
        URI text = authorizedText(book);
        if (text == null) {
            throw new ApiError(HttpStatus.FORBIDDEN, "No hay contenido de lectura autorizado");
        }
        return new String(download(text, "text/plain", false), StandardCharsets.UTF_8);
    }

    private CatalogBook openSearch(JsonNode item) {
        String id = item.path("key").asText("").replaceFirst("^/works/", "");
        return new CatalogBook(Provider.OPEN_LIBRARY, id, firstIsbn(item.path("isbn")),
            item.path("title").asText("Sin título"), item.path("author_name").path(0).asText(""),
            cover(item.path("cover_i").asLong(0)), null, text(item.path("first_publish_year")), false);
    }

    private CatalogBook gutenberg(JsonNode item) {
        String author = item.path("authors").path(0).path("name").asText("");
        if (author.contains(", ")) {
            String[] parts = author.split(", ", 2);
            author = parts[1] + " " + parts[0];
        }
        return new CatalogBook(Provider.GUTENDEX, item.path("id").asText(), null,
            item.path("title").asText("Sin título"), author,
            text(item.path("formats").path("image/jpeg")), text(item.path("summaries").path(0)), null,
            authorizedText(item) != null);
    }

    private URI authorizedText(JsonNode item) {
        if (!item.path("copyright").isBoolean() || item.path("copyright").asBoolean()) {
            return null;
        }
        String id = item.path("id").asText("");
        if (!id.matches("[1-9][0-9]{0,8}") || (!usPublicDomain && !allowedIds.contains(id))) {
            return null;
        }
        JsonNode formats = item.path("formats");
        for (String format : List.of("text/plain; charset=utf-8", "text/plain; charset=us-ascii", "text/plain")) {
            String url = formats.path(format).asText("");
            try {
                URI uri = URI.create(url);
                String path = uri.getPath();
                if ("https".equals(uri.getScheme()) && "www.gutenberg.org".equals(uri.getHost())
                    && uri.getPort() == -1 && uri.getRawUserInfo() == null && uri.getRawQuery() == null
                    && (("/cache/epub/" + id + "/pg" + id + ".txt").equals(path)
                        || ("/ebooks/" + id + ".txt.utf-8").equals(path)
                        || ("/files/" + id + "/" + id + "-0.txt").equals(path))) {
                    return URI.create("https://www.gutenberg.org/cache/epub/" + id + "/pg" + id + ".txt");
                }
            } catch (IllegalArgumentException ignored) {
                // An invalid provider URL is not a content entitlement.
            }
        }
        return null;
    }

    private JsonNode get(URI uri) {
        return get(uri, false);
    }

    private JsonNode get(URI uri, boolean allowMissing) {
        byte[] bytes = download(uri, "application/json", allowMissing);
        try {
            return bytes == null ? null : json.readTree(bytes);
        } catch (RuntimeException error) {
            throw new ApiError(HttpStatus.BAD_GATEWAY, "Respuesta inválida del catálogo externo");
        }
    }

    private byte[] download(URI uri, String accept, boolean allowMissing) {
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(7)).header("Accept", accept)
            .header("User-Agent", "SuperLibrary/1.0 (https://superlibrary.online)").GET().build();
        var pending = client.sendAsync(request, response -> limitedBody());
        try {
            var response = pending.get(7, TimeUnit.SECONDS);
            if (response.statusCode() == 404) {
                if (allowMissing) {
                    return null;
                }
                throw ApiError.missing();
            }
            if (response.statusCode() == 429) {
                throw new ApiError(HttpStatus.SERVICE_UNAVAILABLE, "El catálogo alcanzó su límite temporal");
            }
            if (response.statusCode() != 200 || (accept.equals("text/plain") &&
                !response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT)
                    .startsWith("text/plain"))) {
                throw new ApiError(HttpStatus.BAD_GATEWAY, "El proveedor externo no pudo completar la consulta");
            }
            return response.body();
        } catch (TimeoutException error) {
            throw new ApiError(HttpStatus.GATEWAY_TIMEOUT, "El proveedor externo tardó demasiado");
        } catch (ExecutionException error) {
            if (error.getCause() instanceof java.net.http.HttpTimeoutException) {
                throw new ApiError(HttpStatus.GATEWAY_TIMEOUT, "El proveedor externo tardó demasiado");
            }
            throw new ApiError(HttpStatus.BAD_GATEWAY, "No se pudo obtener el contenido del proveedor externo");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new ApiError(HttpStatus.SERVICE_UNAVAILABLE, "Consulta interrumpida");
        } finally {
            if (!pending.isDone()) {
                pending.cancel(true);
            }
        }
    }

    private static HttpResponse.BodySubscriber<byte[]> limitedBody() {
        var output = new ByteArrayOutputStream();
        var chunks = HttpResponse.BodySubscribers.ofByteArrayConsumer(chunk -> chunk.ifPresent(bytes -> {
            if (bytes.length > MAX_RESPONSE - output.size()) {
                throw new java.io.UncheckedIOException(new IOException("Respuesta del catálogo demasiado grande"));
            }
            output.writeBytes(bytes);
        }));
        return HttpResponse.BodySubscribers.mapping(chunks, ignored -> output.toByteArray());
    }

    private static void requireId(String id, String pattern) {
        if (!id.matches(pattern)) {
            throw ApiError.badRequest("Identificador de catálogo inválido");
        }
    }

    private static String cover(long id) {
        return id > 0 ? "https://covers.openlibrary.org/b/id/" + id + "-M.jpg" : null;
    }

    private static String text(JsonNode node) {
        return node.isValueNode() && !node.isNull() ? node.asText() : null;
    }

    private static String firstIsbn(JsonNode array) {
        for (JsonNode value : array) {
            String isbn = BookIdentity.isbn(value.asText(""));
            if (isbn != null) {
                return isbn;
            }
        }
        return null;
    }

    private static List<CatalogBook> map(JsonNode array, Function<JsonNode, CatalogBook> reader) {
        List<CatalogBook> result = new ArrayList<>();
        array.forEach(item -> result.add(reader.apply(item)));
        return result;
    }
}
