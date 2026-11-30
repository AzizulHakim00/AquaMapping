package com.aquamapper;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
@Profile("esp32")
class Esp32Link {
    private static final long MAX_FRAME_AGE = TimeUnit.MILLISECONDS.toNanos(1200);
    private static final Duration REQUEST_TIMEOUT = Duration.ofMillis(300);

    record Frame(String boot, long sequence, long uptime, boolean moving, boolean driveEnabled,
                 SampleStore.Reading reading, Instant received, long lastContact) {}
    private final HttpClient client = HttpClient.newBuilder()
        .proxy(HttpClient.Builder.NO_PROXY)
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(REQUEST_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();
    private final URI endpoint;
    private final String key;
    private final ObjectMapper json;
    private volatile Frame latest;
    private volatile boolean reachable;

    Esp32Link(ObjectMapper json,
              @Value("${aquamapper.esp32.endpoint:http://192.168.4.1}") URI endpoint,
              @Value("${aquamapper.esp32.key:}") String key) {
        String host = endpoint.getHost();
        if (!"http".equals(endpoint.getScheme()) || host == null ||
            !(host.equals("192.168.4.1") || host.equals("127.0.0.1")) ||
            endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null ||
            !(endpoint.getPath().isEmpty() || endpoint.getPath().equals("/"))) {
            throw new IllegalArgumentException("The ESP32 endpoint must be the boat access point or loopback.");
        }
        if (!key.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("Set AQUAMAPPER_ESP32_KEY to the 64 hex characters on the ESP32.");
        }
        this.json = json;
        this.endpoint = endpoint;
        this.key = key;
    }

    @Scheduled(fixedDelay = 130)
    void poll() {
        try {
            HttpResponse<byte[]> response = send("/v1/state", null);
            if (response.statusCode() != 200 || response.body().length == 0) {
                reachable = false;
                return;
            }
            Frame next = parse(json.readTree(response.body()));
            if (next == null) {
                reachable = false;
                return;
            }
            Frame previous = latest;
            if (previous != null && previous.boot().equals(next.boot()) && previous.sequence() == next.sequence()) {
                next = new Frame(next.boot(), next.sequence(), next.uptime(), next.moving(), next.driveEnabled(),
                    next.reading(), previous.received(), next.lastContact());
            }
            latest = next;
            reachable = true;
        } catch (IOException failure) {
            reachable = false;
        } catch (InterruptedException failure) {
            reachable = false;
            Thread.currentThread().interrupt();
        }
    }

    Frame frame() {
        Frame snapshot = latest;
        return reachable && snapshot != null && System.nanoTime() - snapshot.lastContact() <= MAX_FRAME_AGE
            ? snapshot : null;
    }

    Instant lastReading() {
        Frame snapshot = latest;
        return snapshot == null || snapshot.sequence() == 0 ? null : snapshot.received();
    }

    void start(Frame frame, UUID id, BoatController.Direction direction, int power) {
        command("/v1/start", "boot=" + frame.boot() + "&issued=" + frame.uptime() +
            "&id=" + id + "&direction=" + direction + "&power=" + power);
    }

    void heartbeat(Frame frame, UUID id) {
        command("/v1/heartbeat", "boot=" + frame.boot() + "&id=" + id);
    }

    void stop(UUID id) {
        command("/v1/stop", "id=" + (id == null ? "*" : id));
    }

    private void command(String path, String form) {
        try {
            int status = send(path, form).statusCode();
            if (status == 204) {
                return;
            }
            if (status == 409) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "The ESP32 rejected the motor command. Release the control and try again.");
            }
        } catch (IOException failure) {
            reachable = false;
        } catch (InterruptedException failure) {
            reachable = false;
            Thread.currentThread().interrupt();
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
            "ESP32 command was not confirmed. Release the control and check the boat connection.");
    }

    private HttpResponse<byte[]> send(String path, String form) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(endpoint.resolve(path)).timeout(REQUEST_TIMEOUT)
            .header("X-Aqua-Key", key).header("Accept", "application/json");
        if (form != null) {
            request.header("Content-Type", "application/x-www-form-urlencoded");
            request.POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.US_ASCII));
        }
        var exchange = client.sendAsync(request.build(), response -> {
            long length = response.headers().firstValueAsLong("Content-Length").orElse(-1);
            if (form != null || response.statusCode() != 200) {
                return HttpResponse.BodySubscribers.replacing(new byte[0]);
            }
            if (length < 1 || length > 1024) {
                return HttpResponse.BodySubscribers.replacing(new byte[0]);
            }
            return HttpResponse.BodySubscribers.ofByteArray();
        });
        try {
            return exchange.get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException failure) {
            exchange.cancel(true);
            throw new IOException("ESP32 request did not complete", failure);
        } catch (InterruptedException interrupted) {
            exchange.cancel(true);
            throw interrupted;
        }
    }

    private Frame parse(JsonNode node) {
        if (node == null || node.path("version").asInt() != 1 || !node.path("boot").asText().matches("[0-9a-f]{16}") ||
            !uint32(node.path("sequence")) || !uint32(node.path("uptime")) ||
            !node.path("moving").isBoolean() || !node.path("driveEnabled").isBoolean()) {
            return null;
        }
        return new Frame(node.path("boot").asText(), node.path("sequence").longValue(),
            node.path("uptime").longValue(), node.path("moving").booleanValue(), node.path("driveEnabled").booleanValue(),
            new SampleStore.Reading(number(node, "ph", 0, 14), number(node, "turbidity", -1_000_000, 1_000_000),
                number(node, "temperature", -55, 125), number(node, "phMv", 0, 3400),
                number(node, "turbidityMv", 0, 3400)), Instant.now(), System.nanoTime());
    }

    private boolean uint32(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0 &&
            value.longValue() <= 0xffff_ffffL;
    }

    private Double number(JsonNode node, String property, double min, double max) {
        JsonNode value = node.path(property);
        double numeric = value.asDouble(Double.NaN);
        return value.isNumber() && Double.isFinite(numeric) && numeric >= min && numeric <= max ? numeric : null;
    }
}
