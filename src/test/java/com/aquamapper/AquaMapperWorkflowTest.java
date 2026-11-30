package com.aquamapper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.datasource.url=jdbc:h2:mem:aquamapper-test;DB_CLOSE_DELAY=-1",
    "aquamapper.operator-password=operator-test-pass",
    "aquamapper.viewer-password=viewer-test-pass",
    "aquamapper.secure-cookies=false",
    "server.address=127.0.0.1"
})
class AquaMapperWorkflowTest {
    @LocalServerPort int port;
    @Autowired ObjectMapper json;

    @Test
    void storesRepeatedReadingsInvalidatesMapAndExportsMatchingRows() throws Exception {
        Browser browser = login("operator");
        UUID session = session(browser);
        assertThat(cell(map(browser, session, "ph"), "B2").get("mean").isNull()).isTrue();
        UUID first = UUID.randomUUID();
        assertThat(capture(browser, session, first, "B2").statusCode()).isEqualTo(202);
        waitForCapture(browser, first, "SAVED");
        double firstMean = cell(map(browser, session, "ph"), "B2").get("mean").asDouble();
        assertThat(capture(browser, session, first, "B2").statusCode()).isEqualTo(202);
        UUID second = UUID.randomUUID();
        assertThat(capture(browser, session, second, "B2").statusCode()).isEqualTo(202);
        waitForCapture(browser, second, "SAVED");

        var response = browser.get("/api/sessions/" + session + "/samples?cell=B2");
        JsonNode samples = body(response).get("samples");
        assertThat(samples.size()).isEqualTo(2);
        assertThat(samples.get(1).get("ph").asDouble()).isEqualTo(firstMean);
        JsonNode mean = cell(map(browser, session, "ph"), "B2");
        assertThat(mean.get("readings").asInt()).isEqualTo(2);
        assertThat(mean.get("mean").asDouble()).isCloseTo(
            (samples.get(0).get("ph").asDouble() + firstMean) / 2, within(0.00001));

        var csv = browser.get("/api/sessions/" + session + "/csv?cell=B2");
        assertThat(csv.statusCode()).isEqualTo(200);
        assertThat(csv.headers().firstValue("cache-control")).hasValueSatisfying(s -> assertThat(s).contains("no-store"));
        assertThat(csv.body().lines().count()).isEqualTo(3);
        assertThat(csv.body()).contains(first.toString(), second.toString(), "relative_turbidity_index", "SIMULATION");
        assertThat(browser.get("/api/sessions/" + session + "/csv?cell=A1").body().lines().count()).isEqualTo(1);
    }

    @Test
    void handlesMissingSensorsCancellationAndDisconnects() throws Exception {
        Browser browser = login("operator");
        UUID session = session(browser);
        try {
            UUID cancelled = UUID.randomUUID();
            assertThat(capture(browser, session, cancelled, "A1").statusCode()).isEqualTo(202);
            assertThat(browser.post("/api/capture/" + cancelled + "/cancel", Map.of()).statusCode()).isEqualTo(204);
            waitForCapture(browser, cancelled, "CANCELLED");
            assertThat(cell(map(browser, session, "ph"), "A1").get("samples").asInt()).isZero();
            assertThat(browser.post("/api/simulator/faults", Map.of("missingPh", true)).statusCode()).isEqualTo(200);
            UUID missing = UUID.randomUUID();
            assertThat(capture(browser, session, missing, "B2").statusCode()).isEqualTo(202);
            waitForCapture(browser, missing, "SAVED");
            assertThat(cell(map(browser, session, "ph"), "B2").get("readings").asInt()).isZero();
            assertThat(cell(map(browser, session, "temperature"), "B2").get("readings").asInt()).isEqualTo(1);
            assertThat(browser.get("/api/sessions/" + session + "/csv").body().lines().skip(1).findFirst().orElseThrow().split(",")[5]).isEmpty();

            UUID motion = UUID.randomUUID();
            assertThat(move(browser, motion).statusCode()).isEqualTo(204);
            assertThat(browser.post("/api/simulator/faults", Map.of("disconnected", true)).statusCode()).isEqualTo(200);
            JsonNode state = body(browser.get("/api/state"));
            assertThat(state.get("connected").asBoolean()).isFalse();
            assertThat(state.get("direction").isNull()).isTrue();
            assertThat(move(browser, UUID.randomUUID()).statusCode()).isEqualTo(503);
        } finally {
            browser.post("/api/simulator/faults", Map.of());
        }
        assertThat(body(browser.get("/api/state")).get("connected").asBoolean()).isTrue();
    }

    @Test
    void movementExpiresAndLateRequestsCannotRestartIt() throws Exception {
        Browser browser = login("operator");
        UUID motion = UUID.randomUUID();
        assertThat(move(browser, motion).statusCode()).isEqualTo(204);
        assertThat(body(browser.get("/api/state")).get("direction").asText()).isEqualTo("FORWARD");
        assertThat(browser.post("/api/drive/" + motion + "/heartbeat", Map.of()).statusCode()).isEqualTo(204);
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() ->
            assertThat(body(browser.get("/api/state")).get("direction").isNull()).isTrue());
        assertThat(browser.post("/api/drive/" + motion + "/heartbeat", Map.of()).statusCode()).isEqualTo(409);
        assertThat(move(browser, motion).statusCode()).isEqualTo(409);
        UUID outOfOrder = UUID.randomUUID();
        assertThat(browser.post("/api/drive/stop", Map.of("id", outOfOrder)).statusCode()).isEqualTo(204);
        assertThat(move(browser, outOfOrder).statusCode()).isEqualTo(409);
    }

    @Test
    void rejectsUnauthorizedViewersMissingCsrfAndRevokedJwt() throws Exception {
        assertThat(new Browser().get("/api/state").statusCode()).isEqualTo(401);
        Browser viewer = login("viewer");
        assertThat(viewer.get("/api/state").statusCode()).isEqualTo(200);
        assertThat(move(viewer, UUID.randomUUID()).statusCode()).isEqualTo(403);
        Browser operator = login("operator");
        assertThat(operator.send("/api/drive/stop", "POST", "{}", "application/json", false).statusCode()).isEqualTo(403);
        String token = operator.cookies.getCookieStore().getCookies().stream()
            .filter(cookie -> cookie.getName().equals(Accounts.COOKIE)).findFirst().orElseThrow().getValue();
        assertThat(operator.send("/sign-out", "POST", "_csrf=" + encode(operator.csrf),
            "application/x-www-form-urlencoded", false).statusCode()).isEqualTo(302);
        var replay = HttpRequest.newBuilder(uri("/api/state"))
            .header("Cookie", Accounts.COOKIE + "=" + token).GET().build();
        assertThat(HttpClient.newHttpClient().send(replay, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
    }

    private HttpResponse<String> move(Browser browser, UUID id) throws Exception {
        return browser.post("/api/drive/start", Map.of("id", id, "direction", "FORWARD", "power", 40));
    }

    private HttpResponse<String> capture(Browser browser, UUID session, UUID id, String cell) throws Exception {
        return browser.post("/api/capture", Map.of("id", id, "sessionId", session, "cell", cell));
    }

    private void waitForCapture(Browser browser, UUID id, String status) {
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
            assertThat(body(browser.get("/api/capture/" + id)).get("status").asText()).isEqualTo(status));
    }

    private UUID session(Browser browser) throws Exception {
        var response = browser.post("/api/sessions", Map.of("name", "Test session"));
        assertThat(response.statusCode()).isEqualTo(201);
        return UUID.fromString(body(response).get("id").asText());
    }

    private JsonNode map(Browser browser, UUID session, String metric) throws Exception {
        return body(browser.get("/api/sessions/" + session + "/map/" + metric));
    }

    private JsonNode cell(JsonNode map, String cell) {
        for (JsonNode item : map.get("cells")) {
            if (item.get("cell").asText().equals(cell)) return item;
        }
        throw new AssertionError("Missing " + cell);
    }

    private JsonNode body(HttpResponse<String> response) throws Exception {
        return json.readTree(response.body());
    }

    private Browser login(String role) throws Exception {
        Browser browser = new Browser();
        String token = match(browser.get("/login").body(), "name=\"_csrf\" value=\"([^\"]+)\"");
        String data = "email=" + encode(role + "@aquamapper.local") + "&password=" + role + "-test-pass&_csrf=" + encode(token);
        var signIn = browser.send("/login", "POST", data, "application/x-www-form-urlencoded", false);
        assertThat(signIn.statusCode()).isEqualTo(302);
        assertThat(signIn.headers().allValues("set-cookie")).anySatisfy(cookie ->
            assertThat(cookie).startsWith(Accounts.COOKIE + "=").contains("HttpOnly", "SameSite=Strict"));
        var index = browser.get("/");
        assertThat(index.statusCode()).isEqualTo(200);
        browser.csrf = match(index.body(), "name=\"csrf-token\" content=\"([^\"]+)\"");
        return browser;
    }

    private String match(String html, String regex) {
        var match = Pattern.compile(regex).matcher(html);
        assertThat(match.find()).isTrue();
        return match.group(1);
    }

    private String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private class Browser {
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build();
        private String csrf;

        HttpResponse<String> get(String path) throws Exception {
            return http.send(HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(8)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> post(String path, Object payload) throws Exception {
            return send(path, "POST", json.writeValueAsString(payload), "application/json", true);
        }

        HttpResponse<String> send(String path, String method, String body, String type, boolean csrfRequired) throws Exception {
            HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(8))
                .header("Content-Type", type).method(method, HttpRequest.BodyPublishers.ofString(body));
            if (csrfRequired) request.header("X-CSRF-TOKEN", csrf);
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
