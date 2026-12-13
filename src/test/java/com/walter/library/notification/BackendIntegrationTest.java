package com.walter.library.notification;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.walter.library.catalog.CatalogService;
import com.walter.library.catalog.CatalogBook;
import com.walter.library.catalog.Provider;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

@SpringBootTest(properties = {
    "library.jwt-secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
    "library.resend-key=test-resend",
    "library.loan-job-delay=86400000",
    "library.email-job-delay=86400000",
    "library.cleanup-job-delay=86400000",
    "library.secure-cookies=false",
    "library.gutenberg-allow-us-public-domain=true"
})
@AutoConfigureMockMvc
class BackendIntegrationTest {
    private static final String BASE = "/api/v1";
    private static final String PASSWORD = "Test-library-2026";
    private static final Pattern LINK = Pattern.compile("#token=([A-Za-z0-9_-]{43})");
    private static final List<Email> MAIL = new CopyOnWriteArrayList<>();
    private static final AtomicBoolean FAIL_NEXT_EMAIL = new AtomicBoolean();
    private static final HttpServer EXTERNAL = startServer();

    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcClient jdbc;
    @Autowired PasswordEncoder passwords;
    @Autowired NotificationDelivery delivery;
    @Autowired LibraryJobs jobs;
    @MockitoSpyBean CatalogService catalog;

    @DynamicPropertySource
    static void external(DynamicPropertyRegistry registry) {
        registry.add("library.gutendex-url", () -> origin());
        registry.add("library.open-library-url", () -> origin());
        registry.add("library.resend-url", () -> origin() + "/emails");
    }

    @AfterAll
    static void stopExternal() {
        EXTERNAL.stop(0);
    }

    @Test
    void datedLoanAndBonusAreScopedToTheReader() throws Exception {
        String reader = account("READER").access();
        String admin = account("ADMIN").access();
        long user = body(call(get(BASE + "/me"), reader, null)).path("id").asLong();
        String path = BASE + "/admin/users/" + user + "/bonus";
        var bonus = Map.of("content", "Buen trabajo", "email", true);
        assertEquals(403, call(post(path), reader, bonus).getStatus());
        assertEquals(201, call(post(path), admin, bonus).getStatus());
        assertEquals(1, body(call(get(BASE + "/conversations"), reader, null)).path("items").size());
        doReturn(new CatalogBook(Provider.GUTENDEX, "1", null, "Lectura de prueba", "Autor",
            null, null, null, true)).when(catalog).detail(Provider.GUTENDEX, "1");
        var response = call(post(BASE + "/loans"), reader, Map.of("provider", "GUTENDEX",
            "externalId", "1", "dueDate", Instant.now().plus(7, ChronoUnit.DAYS).toString()));
        assertEquals(201, response.getStatus());
        assertEquals("ACTIVE", body(response).path("status").asText());
        assertEquals(1, notificationCount(body(response).path("id").asLong(), "LOAN_APPROVED"));
    }

    @Test
    void repeatedSignupRequeuesVerificationWithoutChangingPassword() throws Exception {
        String email = email();
        var signup = post(BASE + "/auth/register");
        assertEquals(202, call(signup, null, Map.of("name","Lector","email",email,"password",PASSWORD)).getStatus());
        jdbc.sql("""
            UPDATE account_tokens SET expires_at=now()+interval '20 hours'
            WHERE user_id=(SELECT id FROM users WHERE email=?)
            """).param(email).update();
        assertEquals(202, call(post(BASE + "/auth/register"), null,
            Map.of("name","Otro","email",email,"password","Other-pass-2026")).getStatus());
        assertEquals(1, jdbc.sql("""
            SELECT count(*) FROM notifications n JOIN users u ON u.id=n.user_id
            WHERE u.email=? AND n.status='PENDING' AND n.type='VERIFY'
            """).param(email).query(Integer.class).single());
        login(email, PASSWORD);
    }

    @Test
    void portalRequiresGmail() throws Exception {
        assertEquals(400, call(post(BASE + "/auth/register"), null, Map.of(
            "name", "Lector", "email", "test@example.org", "password", PASSWORD)).getStatus());
    }

    @Test
    void verifiesAccountsRotatesSessionsAndResetsPasswords() throws Exception {
        String email = email();
        assertEquals(202, call(post(BASE + "/auth/register"), null,
            Map.of("name", "Lector", "email", email, "password", PASSWORD, "role", "ADMIN")).getStatus());
        assertEquals("READER", jdbc.sql("SELECT role FROM users WHERE email=?").param(email)
            .query(String.class).single());
        assertTrue(passwords.matches(PASSWORD, jdbc.sql("SELECT password FROM users WHERE email=?").param(email)
            .query(String.class).single()));
        assertEquals(202, call(post(BASE + "/auth/register"), null,
            Map.of("name", "Repetido", "email", email.toUpperCase(), "password", PASSWORD)).getStatus());
        Session first = login(email, PASSWORD);
        assertEquals(403, call(get(BASE + "/admin/users"), first.access(), null).getStatus());
        assertEquals(403, call(post(BASE + "/loans"), first.access(), book(1)).getStatus());

        FAIL_NEXT_EMAIL.set(true);
        delivery.deliver();
        Email verification = findMail(email, "Verifica tu correo");
        assertEquals("PENDING", jdbc.sql("""
            SELECT n.status FROM notifications n JOIN users u ON u.id=n.user_id
            WHERE u.email=? AND n.type='VERIFY'
            """).param(email).query(String.class).single());
        jdbc.sql("UPDATE notifications SET next_attempt_at=now() WHERE status='PENDING'").update();
        delivery.deliver();
        delivery.deliver();
        var verificationAttempts = MAIL.stream().filter(item -> item.to().equals(email)
            && item.subject().equals("Verifica tu correo")).toList();
        assertEquals(2, verificationAttempts.size());
        assertEquals(verificationAttempts.getFirst().key(), verificationAttempts.getLast().key());
        String verify = token(verification);
        assertEquals(204, call(post(BASE + "/auth/verify-email"), null, Map.of("token", verify)).getStatus());
        assertEquals(400, call(post(BASE + "/auth/verify-email"), null, Map.of("token", verify)).getStatus());

        var csrfResponse = call(get(BASE + "/auth/csrf"), null, null);
        assertEquals(200, csrfResponse.getStatus(), csrfResponse.getContentAsString());
        Cookie csrf = csrfResponse.getCookie("XSRF-TOKEN");
        assertNotNull(csrf);
        String csrfHeader = body(csrfResponse).path("token").asText();
        assertEquals(403, call(post(BASE + "/auth/refresh").cookie(first.refresh()), null, null).getStatus());
        var rotated = call(post(BASE + "/auth/refresh").cookie(csrf, first.refresh())
            .header("X-XSRF-TOKEN", csrfHeader), null, null);
        assertEquals(200, rotated.getStatus(), rotated.getContentAsString());
        assertNotEquals(first.refresh().getValue(), rotated.getCookie("sl_refresh").getValue());
        assertEquals(401, call(post(BASE + "/auth/refresh").cookie(csrf, first.refresh())
            .header("X-XSRF-TOKEN", csrfHeader), null, null).getStatus());
        assertEquals(401, call(get(BASE + "/loans/me"), body(rotated).path("accessToken").asText(), null).getStatus());

        Session second = login(email, PASSWORD);
        assertEquals(202, call(post(BASE + "/auth/forgot-password"), null, Map.of("email", email)).getStatus());
        delivery.deliver();
        String reset = token(findMail(email, "Restablece tu contraseña"));
        String changed = "New-library-2026";
        assertEquals(204, call(post(BASE + "/auth/reset-password"), null,
            Map.of("token", reset, "password", changed)).getStatus());
        assertEquals(401, call(get(BASE + "/loans/me"), second.access(), null).getStatus());
        assertEquals(401, call(post(BASE + "/auth/login"), null, Map.of("email", email, "password", PASSWORD)).getStatus());
        Session current = login(email, changed);
        assertEquals(204, call(post(BASE + "/auth/logout").cookie(csrf, current.refresh())
            .header("X-XSRF-TOKEN", csrfHeader), null, null).getStatus());
        assertEquals(401, call(get(BASE + "/loans/me"), current.access(), null).getStatus());
    }

    @Test
    void enforcesConcurrencyReadingRenewalSwapsAndReservations() throws Exception {
        String reader = account("READER").access();
        String stranger = account("READER").access();
        String admin = account("ADMIN").access();
        assertEquals(401, call(get(BASE + "/loans/me"), null, null).getStatus());
        var search = call(get(BASE + "/catalog/search").param("q", "Ejemplo").param("provider", "gutendex")
            .param("size", "1"), reader, null);
        assertEquals(200, search.getStatus(), search.getContentAsString());
        assertEquals(1, body(search).path("items").size());
        assertTrue(body(search).path("hasNext").asBoolean());
        var metadata = call(get(BASE + "/catalog/open-library/OL1W"), reader, null);
        assertEquals(200, metadata.getStatus(), metadata.getContentAsString());
        assertFalse(body(metadata).path("fullTextAvailable").asBoolean());
        assertEquals(403, call(post(BASE + "/loans"), reader,
            Map.of("provider", "OPEN_LIBRARY", "externalId", "OL1W")).getStatus());

        try (var pool = Executors.newFixedThreadPool(8)) {
            var duplicate = pool.invokeAll(List.of(
                () -> call(post(BASE + "/loans"), reader, book(1)).getStatus(),
                () -> call(post(BASE + "/loans"), reader, book(1)).getStatus()));
            assertEquals(List.of(201, 409), List.of(duplicate.getFirst().get(), duplicate.getLast().get()).stream()
                .map(value -> (Integer) value).sorted().toList());
            var futures = IntStream.rangeClosed(2, 8)
                .mapToObj(id -> pool.submit(() -> call(post(BASE + "/loans"), reader, book(id)).getStatus())).toList();
            int success = 0;
            for (var future : futures) {
                int status = future.get(20, TimeUnit.SECONDS);
                assertTrue(status == 201 || status == 409, "Respuesta inesperada: " + status);
                success += status == 201 ? 1 : 0;
            }
            assertEquals(4, success);
        }

        var list = call(get(BASE + "/loans/me"), reader, null);
        assertEquals(200, list.getStatus(), list.getContentAsString());
        var items = body(list).path("items");
        assertEquals(5, items.size());
        JsonNode first = items.get(0);
        long id = first.path("id").asLong();
        long secondId = items.get(1).path("id").asLong();
        String externalId = first.path("externalId").asText();
        assertEquals(404, call(get(BASE + "/loans/" + id), stranger, null).getStatus());
        assertEquals(403, call(get(BASE + "/loans/" + id + "/read"), reader, null).getStatus());
        Instant due = Instant.now().plus(12, ChronoUnit.HOURS);
        var approved = call(patch(BASE + "/admin/loans/" + id + "/approve"), admin, Map.of("dueDate", due.toString()));
        assertEquals(200, approved.getStatus(), approved.getContentAsString());
        assertEquals(200, call(patch(BASE + "/admin/loans/" + secondId + "/approve"), admin,
            Map.of("dueDate", due.toString())).getStatus());
        jobs.updateLoans();
        jobs.updateLoans();
        assertEquals(1, notificationCount(id, "LOAN_REMINDER"));

        doReturn("Texto del libro").when(catalog).readGutenberg(externalId);
        doReturn("Otro libro").when(catalog).readGutenberg(items.get(1).path("externalId").asText());
        assertEquals("Texto del libro", call(get(BASE + "/loans/" + id + "/read"), reader, null).getContentAsString());
        jdbc.sql("UPDATE loans SET start_date=now()-interval '2 days',due_date=now()-interval '1 minute' WHERE id=?")
            .param(id).update();
        assertEquals(403, call(get(BASE + "/loans/" + id + "/read"), reader, null).getStatus());
        assertEquals("Otro libro", call(get(BASE + "/loans/" + secondId + "/read"), reader, null).getContentAsString());
        assertEquals(409, call(post(BASE + "/loans"), reader, book(42)).getStatus());
        jobs.updateLoans();
        jobs.updateLoans();
        assertEquals(1, notificationCount(id, "LOAN_OVERDUE"));

        var renew = call(post(BASE + "/loans/" + id + "/renew"), reader, Map.of("reason", "Continuar la lectura"));
        assertEquals(201, renew.getStatus(), renew.getContentAsString());
        var renewed = call(patch(BASE + "/admin/requests/" + body(renew).path("id").asLong() + "/approve"), admin,
            Map.of("adminResponse", "Aprobado", "dueDate", due.toString()));
        assertEquals(200, renewed.getStatus(), renewed.getContentAsString());
        assertEquals("Texto del libro", call(get(BASE + "/loans/" + id + "/read"), reader, null).getContentAsString());

        assertEquals(201, call(post(BASE + "/reservations"), reader, book(50)).getStatus());
        var change = call(post(BASE + "/loans/" + id + "/change"), reader,
            Map.of("provider", "GUTENDEX", "externalId", "50", "reason", "Quiero cambiar el libro"));
        assertEquals(201, change.getStatus(), change.getContentAsString());
        long changeId = body(change).path("id").asLong();
        assertEquals(400, call(patch(BASE + "/admin/requests/" + changeId + "/approve"), admin,
            Map.of("adminResponse", "Sin fecha")).getStatus());
        assertEquals("ACTIVE", body(call(get(BASE + "/loans/" + id), reader, null)).path("status").asText());
        var changed = call(patch(BASE + "/admin/requests/" + changeId + "/approve"), admin,
            Map.of("adminResponse", "Aprobado", "dueDate", due.toString()));
        assertEquals(200, changed.getStatus(), changed.getContentAsString());
        assertEquals("RETURNED", body(call(get(BASE + "/loans/" + id), reader, null)).path("status").asText());
        assertEquals(409, call(post(BASE + "/loans"), reader, book(51)).getStatus());
        assertEquals("FULFILLED", body(call(get(BASE + "/reservations"), reader, null))
            .path("items").path(0).path("status").asText());
        assertEquals(200, call(get(BASE + "/admin/audit"), admin, null).getStatus());
        assertEquals(200, call(get(BASE + "/admin/statistics"), admin, null).getStatus());
    }

    @Test
    void protectsConversationsAndDisabledAccounts() throws Exception {
        var reader = account("READER");
        String stranger = account("READER").access();
        String admin = account("ADMIN").access();
        var created = call(post(BASE + "/conversations"), reader.access(),
            Map.of("subject", "Consulta", "content", "¿Cuándo se aprueba un préstamo?"));
        assertEquals(201, created.getStatus(), created.getContentAsString());
        long id = body(created).path("id").asLong();
        assertEquals(404, call(get(BASE + "/conversations/" + id + "/messages"), stranger, null).getStatus());
        var reply = call(post(BASE + "/admin/conversations/" + id + "/messages"), admin, Map.of("content", "Hoy"));
        assertEquals(201, reply.getStatus(), reply.getContentAsString());
        assertEquals(204, call(patch(BASE + "/conversations/" + id + "/read"), reader.access(),
            Map.of("throughMessageId", body(reply).path("id").asLong())).getStatus());
        assertTrue(body(call(get(BASE + "/conversations/" + id + "/messages"), reader.access(), null))
            .path("items").path(1).path("readAt").isString());
        assertEquals(200, call(patch(BASE + "/admin/conversations/" + id), admin,
            Map.of("status", "RESOLVED")).getStatus());
        assertEquals(409, call(post(BASE + "/conversations/" + id + "/messages"), reader.access(),
            Map.of("content", "Consulta adicional")).getStatus());
        assertEquals(200, call(patch(BASE + "/admin/users/" + body(created).path("userId").asLong()), admin,
            Map.of("enabled", false)).getStatus());
        assertEquals(401, call(get(BASE + "/conversations"), reader.access(), null).getStatus());
    }

    @Test
    void rejectsUntrustedOriginsAndLimitsRepeatedLoginAttempts() throws Exception {
        String missing = email();
        for (int attempt = 0; attempt < 10; attempt++) {
            assertEquals(401, call(post(BASE + "/auth/login"), null,
                Map.of("email", missing, "password", PASSWORD)).getStatus());
        }
        assertEquals(429, call(post(BASE + "/auth/login"), null,
            Map.of("email", missing, "password", PASSWORD)).getStatus());
        assertEquals(403, call(options(BASE + "/auth/login")
            .header("Origin", "https://otro.example").header("Access-Control-Request-Method", "POST"),
            null, null).getStatus());
        var preflight = call(options(BASE + "/auth/login").header("Origin", "http://localhost:4200")
            .header("Access-Control-Request-Method", "POST").header("Access-Control-Request-Headers", "content-type"),
            null, null);
        assertEquals(200, preflight.getStatus());
        assertEquals("http://localhost:4200", preflight.getHeader("Access-Control-Allow-Origin"));
    }

    private int notificationCount(long loan, String type) {
        return jdbc.sql("SELECT count(*) FROM notifications WHERE loan_id=? AND type=?")
            .params(loan, type).query(Integer.class).single();
    }

    private Session account(String role) throws Exception {
        String email = email();
        jdbc.sql("""
            INSERT INTO users(name,email,password,role,enabled,email_verified,created_at,updated_at)
            VALUES ('Prueba',?,?,?,true,true,now(),now())
            """).params(email, passwords.encode(PASSWORD), role).update();
        return login(email, PASSWORD);
    }

    private Session login(String email, String password) throws Exception {
        var response = call(post(BASE + "/auth/login"), null, Map.of("email", email, "password", password));
        assertEquals(200, response.getStatus(), response.getContentAsString());
        return new Session(body(response).path("accessToken").asText(), response.getCookie("sl_refresh"));
    }

    private MockHttpServletResponse call(MockHttpServletRequestBuilder request, String access, Object value)
        throws Exception {
        if (access != null) {
            request.header("Authorization", "Bearer " + access);
        }
        if (value != null) {
            request.contentType("application/json").content(json.writeValueAsString(value));
        }
        return mvc.perform(request).andReturn().getResponse();
    }

    private JsonNode body(MockHttpServletResponse response) throws Exception {
        return json.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }

    private static Map<String, String> book(int id) {
        return Map.of("provider", "GUTENDEX", "externalId", Integer.toString(id));
    }

    private static String email() {
        return UUID.randomUUID() + "@gmail.com";
    }

    private static Email findMail(String email, String subject) {
        return MAIL.stream().filter(item -> item.to().equals(email) && item.subject().equals(subject))
            .findFirst().orElseThrow();
    }

    private static String token(Email email) {
        var link = LINK.matcher(email.html());
        assertTrue(link.find());
        return link.group(1);
    }

    private static String origin() {
        return "http://127.0.0.1:" + EXTERNAL.getAddress().getPort();
    }

    private static HttpServer startServer() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/books/", exchange -> {
                String route = exchange.getRequestURI().getPath().substring("/books/".length());
                respond(exchange, 200, route.isBlank()
                    ? "{\"count\":3,\"next\":null,\"results\":[" + fixture(1) + "," + fixture(2) + "," + fixture(3) + "]}"
                    : fixture(Integer.parseInt(route.replace("/", ""))));
            });
            server.createContext("/works/OL1W.json", exchange -> respond(exchange, 200,
                "{\"title\":\"Metadatos\",\"authors\":[{\"author\":{\"key\":\"/authors/OL2A\"}}]}"));
            server.createContext("/works/OL1W/editions.json", exchange -> respond(exchange, 200, "{\"entries\":[]}"));
            server.createContext("/authors/OL2A.json", exchange -> respond(exchange, 200, "{\"name\":\"Autora\"}"));
            server.createContext("/emails", exchange -> {
                var payload = JsonMapper.builder().build().readTree(exchange.getRequestBody().readAllBytes());
                String subject = payload.path("subject").asText();
                MAIL.add(new Email(payload.path("to").path(0).asText(), subject, payload.path("html").asText(),
                    exchange.getRequestHeaders().getFirst("Idempotency-Key")));
                respond(exchange, subject.equals("Verifica tu correo") && FAIL_NEXT_EMAIL.getAndSet(false) ? 503 : 200, "{}");
            });
            server.start();
            return server;
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    private static String fixture(int id) {
        return """
            {"id":%d,"title":"Ejemplo %d","authors":[{"name":"Autora, Ana"}],"copyright":false,
             "formats":{"text/plain; charset=utf-8":"https://www.gutenberg.org/ebooks/%d.txt.utf-8"}}
            """.formatted(id, id, id);
    }

    private static void respond(HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var stream = exchange.getResponseBody()) {
            stream.write(bytes);
        }
    }

    private record Session(String access, Cookie refresh) {}
    private record Email(String to, String subject, String html, String key) {}
}
