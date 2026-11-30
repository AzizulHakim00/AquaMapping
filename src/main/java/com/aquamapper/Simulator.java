package com.aquamapper;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class Simulator {
    private static final Logger log = LoggerFactory.getLogger(Simulator.class);
    private static final long WATCHDOG = TimeUnit.MILLISECONDS.toNanos(650);
    private static final long CAPTURE_DELAY = TimeUnit.MILLISECONDS.toNanos(1400);

    enum Direction { FORWARD, REVERSE, LEFT, RIGHT }

    record Faults(boolean disconnected, boolean missingPh, boolean missingTurbidity, boolean missingTemperature) {}
    record Motion(UUID id, String loginId, Direction direction, int power, long expires) {}
    record Capture(UUID id, UUID sessionId, String cell, String status, String message) {}
    record Pending(Capture capture, String loginId, long finishes) {}
    record State(boolean connected, Instant lastReadingAt, SampleStore.Reading reading,
                 Direction direction, int motorPower, Capture capture, Faults faults, long sampleVersion) {}

    private final SampleStore store;
    private final Accounts accounts;
    private final Cache<UUID, Boolean> closedMotions = Caffeine.newBuilder()
        .maximumSize(5000).expireAfterWrite(Duration.ofMinutes(10)).build();
    private final Cache<UUID, Capture> completedCaptures = Caffeine.newBuilder()
        .maximumSize(1000).expireAfterWrite(Duration.ofMinutes(30)).build();
    private Faults faults = new Faults(false, false, false, false);
    private Motion motion;
    private Pending pending;
    private Capture latest;
    private long sampleVersion;
    private Instant lastReading;
    private SampleStore.Reading reading;

    Simulator(SampleStore store, Accounts accounts) {
        this.store = store;
        this.accounts = accounts;
        refreshReading();
    }

    synchronized State state() {
        tick();
        return new State(!faults.disconnected(), lastReading, reading,
            motion == null ? null : motion.direction(), motion == null ? 0 : motion.power(), latest, faults, sampleVersion);
    }

    synchronized void start(String login, UUID id, Direction direction, Integer power) {
        requireActiveLogin(login);
        if (id == null || direction == null || power == null || power < 1 || power > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a direction and a motor power from 1 to 100%.");
        }
        tick();
        requireConnection();
        if (closedMotions.getIfPresent(id) != null || pending != null ||
            (motion != null && (!motion.loginId().equals(login) || !motion.id().equals(id)))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Stop the current action before moving.");
        }
        motion = new Motion(id, login, direction, power, System.nanoTime() + WATCHDOG);
    }

    synchronized void heartbeat(String login, UUID id) {
        requireActiveLogin(login);
        tick();
        requireConnection();
        if (motion == null || !motion.id().equals(id) || !motion.loginId().equals(login)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Movement stopped. Hold a direction to move again.");
        }
        motion = new Motion(motion.id(), login, motion.direction(), motion.power(), System.nanoTime() + WATCHDOG);
    }

    synchronized void stop(UUID id) {
        if (id == null || (motion != null && motion.id().equals(id))) {
            stopMotion();
        }
        if (id != null) {
            closedMotions.put(id, true);
        }
    }

    private void stopMotion() {
        if (motion != null) {
            closedMotions.put(motion.id(), true);
            motion = null;
        }
    }

    synchronized Capture capture(String login, UUID id, UUID session, String cell) {
        requireActiveLogin(login);
        if (id == null || session == null || !SampleStore.CELLS.contains(cell == null ? "" : cell)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a session and a point from A1 to C3.");
        }
        tick();
        SampleStore.Sample existing = store.find(id);
        if (existing != null) {
            return matching(saved(existing), session, cell);
        }
        Capture completed = completedCaptures.getIfPresent(id);
        if (completed != null) {
            return matching(completed, session, cell);
        }
        if (pending != null && pending.capture().id().equals(id)) {
            return matching(pending.capture(), session, cell);
        }
        requireConnection();
        store.requireSession(session);
        if (motion != null || pending != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Stop the boat and finish any current capture first.");
        }
        if (faults.missingPh() && faults.missingTurbidity() && faults.missingTemperature()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "All sensor readings are unavailable.");
        }
        latest = new Capture(id, session, cell, "PENDING", "Recording sample at " + cell + "…");
        pending = new Pending(latest, login, System.nanoTime() + CAPTURE_DELAY);
        return latest;
    }

    private Capture matching(Capture previous, UUID session, String cell) {
        if (!previous.sessionId().equals(session) || !previous.cell().equals(cell)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This capture ID belongs to another sampling point.");
        }
        return previous;
    }

    synchronized Capture status(UUID id) {
        tick();
        if (pending != null && pending.capture().id().equals(id)) {
            return pending.capture();
        }
        Capture completed = completedCaptures.getIfPresent(id);
        if (completed == null) {
            SampleStore.Sample sample = store.find(id);
            if (sample != null) {
                return saved(sample);
            }
        }
        if (completed == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Capture not found.");
        }
        return completed;
    }

    synchronized void cancel(UUID id) {
        tick();
        if (pending != null && pending.capture().id().equals(id)) {
            finish("CANCELLED", "Sample cancelled.");
        }
    }

    synchronized State setFaults(Faults next) {
        faults = next;
        if (faults.disconnected()) {
            stopMotion();
            if (pending != null) {
                finish("CANCELLED", "Sample cancelled because the connection was lost.");
            }
        } else {
            refreshReading();
        }
        return state();
    }

    synchronized void userSignedOut(String login) {
        if (motion != null && motion.loginId().equals(login)) {
            stopMotion();
        }
        if (pending != null && pending.loginId().equals(login)) {
            finish("CANCELLED", "Sample cancelled when the operator signed out.");
        }
    }

    @Scheduled(fixedDelay = 75)
    synchronized void tick() {
        long now = System.nanoTime();
        if (motion != null && (now - motion.expires() >= 0 || !accounts.isActive(motion.loginId()))) {
            stopMotion();
        }
        if (!faults.disconnected() && Instant.now().isAfter(lastReading.plusSeconds(1))) {
            refreshReading();
        }
        if (pending != null && !accounts.isActive(pending.loginId())) {
            finish("CANCELLED", "Sample cancelled because the operator sign-in expired.");
        } else if (pending != null && now - pending.finishes() >= 0) {
            commitCapture();
        }
    }

    private void commitCapture() {
        Capture request = pending.capture();
        SampleStore.Reading values = measure(SampleStore.CELLS.indexOf(request.cell()), request.id().hashCode());
        if (values.ph() == null && values.turbidity() == null && values.temperature() == null) {
            finish("FAILED", "No sensor readings were available.");
            return;
        }
        try {
            store.save(new SampleStore.Sample(request.id(), request.sessionId(), request.cell(), Instant.now(),
                values.ph(), values.turbidity(), values.temperature(), "SIMULATION"));
            sampleVersion++;
            finish("SAVED", "Sample saved at " + request.cell() + ".");
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException failure) {
            log.error("Saving simulated capture {} failed", request.id(), failure);
            finish("FAILED", "The sample could not be saved. Please try again.");
        }
    }

    private void finish(String status, String message) {
        Capture capture = pending.capture();
        latest = new Capture(capture.id(), capture.sessionId(), capture.cell(), status, message);
        completedCaptures.put(capture.id(), latest);
        pending = null;
    }

    private Capture saved(SampleStore.Sample sample) {
        return new Capture(sample.id(), sample.sessionId(), sample.cell(), "SAVED", "Sample saved at " + sample.cell() + ".");
    }

    private void requireActiveLogin(String login) {
        if (!accounts.isActive(login)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign in to continue.");
        }
    }

    private void requireConnection() {
        if (faults.disconnected()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Boat disconnected.");
        }
    }

    private void refreshReading() {
        lastReading = Instant.now();
        reading = measure(4, (int) lastReading.getEpochSecond());
    }

    private SampleStore.Reading measure(int cell, int variation) {
        int jitter = Math.floorMod(variation, 13) - 6;
        return new SampleStore.Reading(
            faults.missingPh() ? null : (730 + cell * 2 + jitter) / 100.0,
            faults.missingTurbidity() ? null : (190 + cell * 14 + jitter) / 10.0,
            faults.missingTemperature() ? null : (2690 + cell * 12 + jitter) / 100.0);
    }
}
