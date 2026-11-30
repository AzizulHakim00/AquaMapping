package com.aquamapper;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:aquamapper-esp32-test;DB_CLOSE_DELAY=-1",
    "aquamapper.operator-password=operator-test-pass",
    "aquamapper.viewer-password=viewer-test-pass",
    "server.address=127.0.0.1"
})
@ActiveProfiles("esp32")
@AutoConfigureMockMvc
class Esp32WorkflowTest {
    private static final String KEY = "123456789abcdef0".repeat(4);
    private static final UUID SIMULATED = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID FIELD = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final DeviceStub DEVICE = new DeviceStub();

    @Autowired BoatController boat;
    @Autowired Accounts accounts;
    @Autowired SampleStore store;
    @Autowired MockMvc mvc;
    @Autowired org.springframework.security.oauth2.jwt.JwtDecoder decoder;

    @DynamicPropertySource
    static void injectDevice(DynamicPropertyRegistry properties) {
        properties.add("aquamapper.esp32.endpoint", () -> "http://127.0.0.1:" + DEVICE.server.getAddress().getPort());
        properties.add("aquamapper.esp32.key", () -> KEY);
    }

    @AfterAll
    static void stopStub() {
        DEVICE.server.stop(0);
    }

    @Test
    void routesHardwareCommandsAndStoresOnlyNewCalibratedFrames() throws Exception {
        String jwt = accounts.issue("operator@aquamapper.local", "OPERATOR");
        Cookie cookie = new Cookie(Accounts.COOKIE, jwt);
        String login = decoder.decode(jwt).getId();

        await().until(() -> boat.state().connected());
        assertThat(boat.state().reading().phMv()).isEqualTo(1501);
        assertThat(boat.state().driveEnabled()).isFalse();
        assertThat(store.sessions()).extracting(SampleStore.Session::id).containsExactly(FIELD);
        mvc.perform(get("/").cookie(cookie)).andExpect(status().isOk())
            .andExpect(content().string(org.hamcrest.Matchers.containsString("ESP32 Mode")));
        mvc.perform(get("/api/sessions/{id}/map/ph", SIMULATED).cookie(cookie)).andExpect(status().isNotFound());
        assertThatThrownBy(() -> boat.setFaults(new BoatController.Faults(true, false, false, false)))
            .isInstanceOf(ResponseStatusException.class);

        UUID motion = UUID.randomUUID();
        assertThatThrownBy(() -> boat.start(login, motion, BoatController.Direction.FORWARD, 35))
            .isInstanceOf(ResponseStatusException.class);
        assertThat(DEVICE.commands.get()).isZero();
        DEVICE.enabled = true;
        await().until(() -> boat.state().driveEnabled());
        boat.start(login, motion, BoatController.Direction.FORWARD, 35);
        boat.heartbeat(login, motion);
        assertThat(DEVICE.lastStart).contains("direction=FORWARD", "power=35", "id=" + motion);
        boat.stop(motion);
        await().until(() -> !boat.state().moving());
        assertThat(DEVICE.commands.get()).isEqualTo(3);

        UUID cancelled = UUID.randomUUID();
        boat.capture(login, cancelled, FIELD, "A1");
        DEVICE.authorized = false;
        await().until(() -> !boat.state().connected());
        assertThat(boat.status(cancelled).status()).isEqualTo("CANCELLED");
        DEVICE.authorized = true;
        await().until(() -> boat.state().connected());
        UUID sample = UUID.randomUUID();
        boat.capture(login, sample, FIELD, "B2");
        // Hold the first sequence constant through settling. The next five are the only ones that count.
        Thread.sleep(Duration.ofSeconds(20).plusMillis(100));
        for (int sequence = 2; sequence <= 5; sequence++) {
            DEVICE.sequence.set(sequence);
            int expected = sequence - 1;
            await().atMost(Duration.ofSeconds(3)).until(() ->
                boat.status(sample).message().contains("(" + expected + "/5)"));
        }
        assertThat(boat.status(sample).status()).isEqualTo("PENDING");
        DEVICE.sequence.set(6);
        await().until(() -> boat.status(sample).status().equals("SAVED"));

        SampleStore.Sample saved = store.find(sample);
        assertThat(saved.ph()).isCloseTo(7.4, within(0.00001));
        assertThat(saved.phMv()).isEqualTo(1504.0);
        assertThat(saved.turbidity()).isNull();
        assertThat(saved.source()).isEqualTo("ESP32");
        mvc.perform(get("/api/sessions/{id}/csv", FIELD).cookie(cookie)).andExpect(status().isOk())
            .andExpect(content().string(org.hamcrest.Matchers.containsString(",1504.0,903.0,25.0,7.4,,ESP32,")));
    }

    private static final class DeviceStub {
        private final HttpServer server;
        private final AtomicInteger commands = new AtomicInteger();
        private final AtomicInteger sequence = new AtomicInteger(1);
        private final long started = System.nanoTime();
        private volatile boolean authorized = true;
        private volatile boolean enabled;
        private volatile boolean moving;
        private volatile String lastStart;

        private DeviceStub() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/v1/", this::handle);
                server.start();
            } catch (IOException error) {
                throw new IllegalStateException(error);
            }
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                if (!authorized || !KEY.equals(exchange.getRequestHeaders().getFirst("X-Aqua-Key"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                String path = exchange.getRequestURI().getPath();
                if (path.equals("/v1/state")) {
                    int index = sequence.get();
                    long uptime = Duration.ofNanos(System.nanoTime() - started).toMillis();
                    String state = """
                        {"version":1,"boot":"abcdef0000000001","sequence":%d,"uptime":%d,"moving":%b,
                         "driveEnabled":%b,"ph":%s,"turbidity":null,"temperature":25,"phMv":%d,"turbidityMv":903}
                        """.formatted(index, uptime, moving, enabled, 7 + index / 10.0, 1500 + index);
                    byte[] bytes = state.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                    return;
                }
                commands.incrementAndGet();
                if (path.equals("/v1/start")) {
                    lastStart = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.US_ASCII);
                    moving = true;
                } else if (path.equals("/v1/stop")) {
                    moving = false;
                }
                exchange.sendResponseHeaders(204, -1);
            }
        }
    }
}
