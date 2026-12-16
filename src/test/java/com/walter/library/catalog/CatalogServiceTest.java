package com.walter.library.catalog;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CatalogServiceTest {
    @Test
    void skipsEmptySearchAndPreservesRestrictionsAndEncodedTerms() throws Exception {
        var query = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/books/", exchange -> {
            try (exchange) {
                query.set(exchange.getRequestURI().getRawQuery());
                byte[] results = "{\"count\":0,\"results\":[],\"next\":null}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, results.length);
                exchange.getResponseBody().write(results);
            }
        });
        server.start();
        try {
            URI url = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var service = new CatalogService(JsonMapper.builder().build(), url, url, "1342", false);
            service.search(Provider.GUTENDEX, "", "all", 0, 32);
            assertEquals("ids=1342&page=1", query.get());
            service.search(Provider.GUTENDEX, "   ", "all", 1, 32);
            assertEquals("ids=1342&page=2", query.get());
            service.search(Provider.GUTENDEX, " A & B ", "all", 0, 32);
            assertEquals("ids=1342&search=A%20%26%20B&page=1", query.get());
        } finally {
            server.stop(0);
        }
    }
}
