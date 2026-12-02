package com.aquamapper;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class BoatController {
    private static final Logger log = LoggerFactory.getLogger(BoatController.class);
    private static final long WATCHDOG = TimeUnit.MILLISECONDS.toNanos(650);
    private static final long SETTLE = TimeUnit.SECONDS.toNanos(20);
    private static final long CAPTURE_TIMEOUT = TimeUnit.SECONDS.toNanos(15);
    private static final int REAL_READINGS = 5;
    private static final long CAPTURE_DELAY = TimeUnit.MILLISECONDS.toNanos(1400);

    enum Direction { FORWARD, REVERSE, LEFT, RIGHT }

    record Faults(boolean disconnected, boolean missingPh, boolean missingTurbidity, boolean missingTemperature) {}
    record Motion(UUID id, String loginId, Direction direction, int power, long expires, String boot, Integer target) {}
    record Capture(UUID id, UUID sessionId, String cell, String status, String message) {}
    record Pending(Capture capture, String loginId, long settleUntil, String boot, long sequence,
                   List<SampleStore.Reading> readings) {}
    record State(boolean connected, Instant lastReadingAt, SampleStore.Reading reading,
                 Direction direction, int motorPower, Capture capture, Faults faults, long sampleVersion,
                 boolean moving, boolean driveEnabled, PondBridge.Status pond) {}

    private final SampleStore store;
    private final Accounts accounts;
    private final Esp32Link link;
    private final PondBridge pond;
    private Motion arrivedMotion;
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

    BoatController(SampleStore store, Accounts accounts, Optional<Esp32Link> hardware,
                   @Value("${aquamapper.pond-frame:}") String pondFrame) {
        this.store = store;
        this.accounts = accounts;
        this.link = hardware.orElse(null);
        pond = link == null && !pondFrame.isBlank() ? new PondBridge(pondFrame) : null;
        refreshReading();
    }

    synchronized State state() {
        tick();
        Esp32Link.Frame frame = link == null ? null : link.frame();
        boolean connected = link == null ? !faults.disconnected() : frame != null;
        return new State(connected, link == null ? lastReading : link.lastReading(),
            link == null ? reading : frame == null ? null : frame.reading(),
            motion == null ? null : motion.direction(), motion == null ? 0 : motion.power(), latest,
            link == null ? faults : null, sampleVersion,
            motion != null || (frame != null && frame.moving()), link == null || (frame != null && frame.driveEnabled()),
            pond == null ? null : pond.status(arrivedMotion == null ? null : arrivedMotion.id()));
    }

    void start(String login, UUID id, Direction direction, Integer power) {
        start(login, id, direction, power, null);
    }

    synchronized void start(String login, UUID id, Direction direction, Integer power, String target) {
        requireActiveLogin(login);
        if (id == null || (direction == null) == (target == null) || power == null || power < 1 || power > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a direction and a motor power from 1 to 100%.");
        }
        if (target != null && (pond == null || !SampleStore.CELLS.contains(target) || power < 20)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Pond navigation requires a point from A1 to D4 and at least 20% power.");
        }
        tick();
        Esp32Link.Frame frame = requireConnection();
        if (closedMotions.getIfPresent(id) != null || pending != null ||
            (motion != null && (!motion.loginId().equals(login) || !motion.id().equals(id)))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Stop the current action before moving.");
        }
        String boot = null;
        if (frame != null) {
            if (!frame.driveEnabled() || (frame.moving() && motion == null)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Motors are disabled or have not stopped.");
            }
            try {
                link.start(frame, id, direction, power);
                boot = frame.boot();
            } catch (ResponseStatusException failure) {
                closedMotions.put(id, true);
                stopBestEffort(id);
                throw failure;
            }
        }
        Integer cell = target == null ? null : SampleStore.CELLS.indexOf(target);
        if (pond != null) {
            pond.arrived = null;
            arrivedMotion = null;
            if (cell != null) pond.selected = cell;
        }
        motion = new Motion(id, login, direction, power, System.nanoTime() + WATCHDOG, boot, cell);
    }

    synchronized void heartbeat(String login, UUID id) {
        requireActiveLogin(login);
        tick();
        Esp32Link.Frame frame = requireConnection();
        if (arrivedMotion != null && arrivedMotion.id().equals(id) && arrivedMotion.loginId().equals(login)) return;
        if (motion == null || !motion.id().equals(id) || !motion.loginId().equals(login)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Movement stopped. Hold a direction to move again.");
        }
        if (frame != null) {
            if (!frame.boot().equals(motion.boot())) {
                stopMotion();
                throw new ResponseStatusException(HttpStatus.CONFLICT, "The ESP32 restarted. Hold a direction to move again.");
            }
            try {
                link.heartbeat(frame, id);
            } catch (ResponseStatusException failure) {
                stopMotion();
                throw failure;
            }
        }
        motion = new Motion(id, login, motion.direction(), motion.power(), System.nanoTime() + WATCHDOG, motion.boot(), motion.target());
    }

    synchronized void stop(UUID id) {
        if (pond != null) tick();
        boolean matches = motion != null && motion.id().equals(id);
        if (id == null || matches) {
            forgetMotion();
        }
        if (id != null) {
            closedMotions.put(id, true);
        }
        if (link != null && (id == null || matches)) {
            link.stop(id);
        }
    }

    private UUID forgetMotion() {
        if (motion == null) {
            return null;
        }
        UUID id = motion.id();
        closedMotions.put(id, true);
        motion = null;
        return id;
    }

    private void stopMotion() {
        UUID id = forgetMotion();
        if (id != null && link != null) {
            stopBestEffort(id);
        }
    }

    private void stopBestEffort(UUID id) {
        try {
            link.stop(id);
        } catch (ResponseStatusException failure) {
            // The ESP32 stops independently when its movement lease expires.
        }
    }

    synchronized Capture capture(String login, UUID id, UUID session, String cell) {
        requireActiveLogin(login);
        if (id == null || session == null || !(link == null ? SampleStore.CELLS : SampleStore.HARDWARE_CELLS).contains(cell == null ? "" : cell)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a session and a valid sampling point.");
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
        Esp32Link.Frame frame = requireConnection();
        store.requireSession(session);
        if (motion != null || pending != null || (frame != null && frame.moving())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Stop the boat and finish any current capture first.");
        }
        if (pond != null) {
            pond.selected = SampleStore.CELLS.indexOf(cell);
            if (!pond.inRange(pond.selected)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Pilot to " + cell + " before collecting a sample.");
            }
        }
        if (!hasMeasurement(frame == null ? reading : frame.reading())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "All sensor readings are unavailable.");
        }
        latest = new Capture(id, session, cell, "PENDING", frame == null
            ? "Recording sample at " + cell + "…" : "Letting probes settle at " + cell + " (20 seconds)…");
        pending = new Pending(latest, login, System.nanoTime() + (frame == null ? CAPTURE_DELAY : SETTLE),
            frame == null ? null : frame.boot(), frame == null ? 0 : frame.sequence(), new ArrayList<>(REAL_READINGS));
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
        if (link != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Fault injection is available in Simulation Mode.");
        }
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
    synchronized void updateSimulation() {
        tick();
        if (pond != null) {
            double remaining = pending == null ? 0 :
                Math.max(0, (pending.settleUntil() - System.nanoTime()) / 1.0e9);
            pond.publish(!faults.disconnected(), remaining, latest, reading, sampleVersion);
        }
    }

    synchronized void tick() {
        long now = System.nanoTime();
        Esp32Link.Frame frame = link == null ? null : link.frame();
        if (motion != null && (now - motion.expires() >= 0 || !accounts.isActive(motion.loginId()) ||
            (link != null && (frame == null || !frame.boot().equals(motion.boot()))))) {
            stopMotion();
        }
        if (pond != null && pond.advance(now, motion)) {
            arrivedMotion = motion;
            forgetMotion();
        }
        if (link == null && !faults.disconnected() && Instant.now().isAfter(lastReading.plusSeconds(1))) {
            refreshReading();
        }
        if (pending == null) {
            return;
        }
        if (!accounts.isActive(pending.loginId())) {
            finish("CANCELLED", "Sample cancelled because the operator sign-in expired.");
            return;
        }
        if (link != null) {
            advanceHardwareCapture(frame, now);
        } else if (now - pending.settleUntil() >= 0) {
            Capture request = pending.capture();
            int variation = request.id().hashCode();
            var measured = pond == null ? measure(sampleIndex(request.cell()), variation)
                : pond.sensors(faults, variation);
            if (pond != null) {
                reading = measured;
                lastReading = Instant.now();
            }
            commitCapture(measured, "SIMULATION");
        }
    }

    private void advanceHardwareCapture(Esp32Link.Frame frame, long now) {
        if (frame == null || frame.moving() || !frame.boot().equals(pending.boot())) {
            finish("CANCELLED", "Sample cancelled. Keep the boat connected and stopped while capturing.");
            return;
        }
        if (now - pending.settleUntil() < 0) {
            pending = new Pending(pending.capture(), pending.loginId(), pending.settleUntil(),
                pending.boot(), frame.sequence(), pending.readings());
            return;
        }
        if (now - pending.settleUntil() > CAPTURE_TIMEOUT) {
            finish("FAILED", "Timed out waiting for new sensor readings.");
            return;
        }
        if (frame.sequence() == 0 || frame.sequence() == pending.sequence()) {
            return;
        }
        pending.readings().add(frame.reading());
        int collected = pending.readings().size();
        if (collected == REAL_READINGS) {
            commitCapture(new SampleStore.Reading(
                mean(SampleStore.Reading::ph), mean(SampleStore.Reading::turbidity), mean(SampleStore.Reading::temperature),
                mean(SampleStore.Reading::phMv), mean(SampleStore.Reading::turbidityMv)), "ESP32");
        } else {
            Capture request = pending.capture();
            latest = new Capture(request.id(), request.sessionId(), request.cell(), "PENDING",
                "Collecting sensor readings (" + collected + "/" + REAL_READINGS + ")…");
            pending = new Pending(latest, pending.loginId(), pending.settleUntil(), pending.boot(),
                frame.sequence(), pending.readings());
        }
    }

    private Double mean(Function<SampleStore.Reading, Double> metric) {
        double sum = 0;
        for (SampleStore.Reading reading : pending.readings()) {
            Double value = metric.apply(reading);
            if (value == null) {
                return null;
            }
            sum += value;
        }
        return sum / REAL_READINGS;
    }

    private static boolean hasMeasurement(SampleStore.Reading values) {
        return values.ph() != null || values.turbidity() != null || values.temperature() != null;
    }

    private void commitCapture(SampleStore.Reading values, String source) {
        Capture request = pending.capture();
        if (!hasMeasurement(values)) {
            finish("FAILED", "No sensor had a complete set of valid readings.");
            return;
        }
        try {
            store.save(new SampleStore.Sample(request.id(), request.sessionId(), request.cell(), Instant.now(),
                values.ph(), values.turbidity(), values.temperature(), source, values.phMv(), values.turbidityMv()));
            sampleVersion++;
            finish("SAVED", "Sample saved at " + request.cell() + ".");
        } catch (org.springframework.dao.DataAccessException | org.springframework.transaction.TransactionException failure) {
            log.error("Saving capture {} failed", request.id(), failure);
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

    private Esp32Link.Frame requireConnection() {
        Esp32Link.Frame frame = link == null ? null : link.frame();
        if (link == null ? faults.disconnected() : frame == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Boat disconnected.");
        }
        return frame;
    }

    private void refreshReading() {
        lastReading = Instant.now();
        int variation = (int) lastReading.getEpochSecond();
        reading = pond == null ? measure(sampleIndex("B2"), variation) : pond.sensors(faults, variation);
    }

    private int sampleIndex(String cell) {
        int legacy = SampleStore.HARDWARE_CELLS.indexOf(cell);
        return legacy >= 0 ? legacy : 9 + (cell.charAt(0) == 'D' ? 3 + cell.charAt(1) - '1' : cell.charAt(0) - 'A');
    }

    private SampleStore.Reading measure(int cell, int variation) {
        int jitter = Math.floorMod(variation, 13) - 6;
        return new SampleStore.Reading(
            faults.missingPh() ? null : (730 + cell * 2 + jitter) / 100.0,
            faults.missingTurbidity() ? null : (190 + cell * 14 + jitter) / 10.0,
            faults.missingTemperature() ? null : (2690 + cell * 12 + jitter) / 100.0, null, null);
    }
}
