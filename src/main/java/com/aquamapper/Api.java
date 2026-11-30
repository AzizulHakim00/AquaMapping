package com.aquamapper;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
class Api {
    record Start(UUID id, Simulator.Direction direction, Integer power) {}
    record Stop(UUID id) {}
    record CaptureRequest(UUID id, UUID sessionId, String cell) {}
    record SessionRequest(String name) {}
    record Page(List<SampleStore.Sample> samples, boolean hasNext) {}

    private final SampleStore store;
    private final Simulator simulator;

    Api(SampleStore store, Simulator simulator) {
        this.store = store;
        this.simulator = simulator;
    }

    @GetMapping("/state")
    Simulator.State state() {
        return simulator.state();
    }

    @PostMapping("/drive/start")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void start(@AuthenticationPrincipal Jwt jwt, @RequestBody Start request) {
        simulator.start(jwt.getId(), request.id(), request.direction(), request.power());
    }

    @PostMapping("/drive/{id}/heartbeat")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void heartbeat(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        simulator.heartbeat(jwt.getId(), id);
    }

    @PostMapping("/drive/stop")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void stop(@RequestBody Stop request) {
        simulator.stop(request.id());
    }

    @GetMapping("/sessions")
    List<SampleStore.Session> sessions() {
        return store.sessions();
    }

    @PostMapping("/sessions")
    @ResponseStatus(HttpStatus.CREATED)
    SampleStore.Session session(@RequestBody SessionRequest request) {
        return store.createSession(request.name());
    }

    @PostMapping("/capture")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Simulator.Capture capture(@AuthenticationPrincipal Jwt jwt, @RequestBody CaptureRequest request) {
        return simulator.capture(jwt.getId(), request.id(), request.sessionId(), request.cell());
    }

    @GetMapping("/capture/{id}")
    Simulator.Capture captureStatus(@PathVariable UUID id) {
        return simulator.status(id);
    }

    @PostMapping("/capture/{id}/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(@PathVariable UUID id) {
        simulator.cancel(id);
    }

    @GetMapping("/sessions/{id}/map/{metric}")
    SampleStore.Summary map(@PathVariable UUID id, @PathVariable String metric) {
        return store.summary(id, SampleStore.Metric.from(metric));
    }

    @GetMapping("/sessions/{id}/samples")
    Page samples(@PathVariable UUID id, @RequestParam(required = false) String cell,
                 @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to,
                 @RequestParam(defaultValue = "0") int page) {
        if (page < 0 || page > 100_000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select a valid page.");
        }
        var items = store.records(id, new SampleStore.Filter(cell, from, to), 26, page * 25);
        boolean more = items.size() > 25;
        return new Page(more ? items.subList(0, 25) : items, more);
    }

    @GetMapping("/sessions/{id}/csv")
    ResponseEntity<String> csv(@PathVariable UUID id, @RequestParam(required = false) String cell,
                               @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
        var records = store.records(id, new SampleStore.Filter(cell, from, to), 0, 0);
        StringBuilder csv = new StringBuilder(
            "cell,epoch_utc_s,ph_adc_mv,turbidity_adc_mv,temperature_c,ph,relative_turbidity_index,source,sample_id\r\n");
        for (var sample : records) {
            csv.append(sample.cell()).append(',').append(sample.capturedAt().getEpochSecond()).append(",,,")
                .append(number(sample.temperature())).append(',').append(number(sample.ph())).append(',')
                .append(number(sample.turbidity())).append(',').append(sample.source()).append(',')
                .append(sample.id()).append("\r\n");
        }
        return ResponseEntity.ok().contentType(new MediaType("text", "csv", java.nio.charset.StandardCharsets.UTF_8))
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=AquaMapper_samples.csv")
            .body(csv.toString());
    }

    @PostMapping("/simulator/faults")
    Simulator.State faults(@RequestBody Simulator.Faults faults) {
        return simulator.setFaults(faults);
    }

    private String number(Double value) {
        return value == null ? "" : value.toString();
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> apiError(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("message", error.getReason()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Map<String, String>> badInput(Exception error) {
        return ResponseEntity.badRequest().body(Map.of("message", "Check the supplied values and try again."));
    }
}
