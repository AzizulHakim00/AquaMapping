package com.aquamapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class PondBridge {
    private static final Logger log = LoggerFactory.getLogger(PondBridge.class);
    private static final double SPEED = 3.6;
    private static final double TURN = 1.75;
    private static final double LIMIT = 10.5;
    private static final double CAPTURE_RADIUS = 1.45;
    private final Path file;
    private final UUID instance = UUID.randomUUID();
    private long lastTick = System.nanoTime();
    private boolean reportedFailure;
    double x = -2.5, z = 9.3, heading, throttle, steering;
    int selected = 13;
    String arrived;

    record Status(String point, String arrived, UUID arrivedMotion, double distance) {}

    PondBridge(String path) {
        file = Path.of(path).toAbsolutePath().normalize();
    }

    Status status(UUID arrivedMotion) {
        return new Status(SampleStore.CELLS.get(selected), arrived, arrivedMotion, distance(selected));
    }

    static double x(int cell) { return (cell % 4 - 1.5) * 5.0; }
    static double z(int cell) { return (cell / 4 - 1.5) * 5.0; }

    double distance(int cell) {
        return Math.hypot(x - x(cell), z - z(cell));
    }

    boolean inRange(int cell) { return distance(cell) <= CAPTURE_RADIUS; }

    SampleStore.Reading sensors(BoatController.Faults faults, int variation) {
        // A continuous field across the pond, sampled at the simulated probe location.
        double gradient = (Math.clamp(z / 5, -1.5, 1.5) + 1.5) * 4 + Math.clamp(x / 5, -1.5, 1.5) + 1.5;
        int jitter = Math.floorMod(variation, 13) - 6;
        return new SampleStore.Reading(
            faults.missingPh() ? null : rounded((730 + 2 * gradient + jitter) / 100),
            faults.missingTurbidity() ? null : rounded((190 + 14 * gradient + jitter) / 10),
            faults.missingTemperature() ? null : rounded((2690 + 12 * gradient + jitter) / 100),
            null, null);
    }

    private static double rounded(double value) { return Math.round(value * 100) / 100.0; }

    boolean advance(long now, BoatController.Motion motion) {
        double dt = Math.clamp((now - lastTick) / 1.0e9, 0, 0.1);
        lastTick = now;
        throttle = steering = 0;
        if (motion == null || dt == 0) return false;
        double power = motion.power() / 100.0;
        if (motion.target() != null) {
            int cell = motion.target();
            double distance = distance(cell);
            if (distance <= 0.32) {
                arrived = SampleStore.CELLS.get(cell);
                return true;
            }
            double goal = Math.atan2(x(cell) - x, z - z(cell));
            double error = Math.IEEEremainder(goal - heading, Math.TAU);
            steering = Math.clamp(error / (TURN * dt), -1, 1);
            throttle = Math.abs(error) > 0.24 ? 0 : Math.min(power, distance * 0.65);
        } else {
            switch (motion.direction()) {
                case FORWARD -> throttle = power;
                case REVERSE -> throttle = -power;
                case LEFT -> steering = -power;
                case RIGHT -> steering = power;
            }
        }
        heading = Math.IEEEremainder(heading + steering * TURN * dt, Math.TAU);
        x = Math.clamp(x + Math.sin(heading) * throttle * SPEED * dt, -LIMIT, LIMIT);
        z = Math.clamp(z - Math.cos(heading) * throttle * SPEED * dt, -LIMIT, LIMIT);
        return false;
    }

    void publish(boolean connected, double remaining, BoatController.Capture capture, SampleStore.Reading reading, long samples) {
        if (reading == null || !connected) reading = new SampleStore.Reading(null, null, null, null, null);
        String data = String.format(Locale.ROOT,
            "AQUAMAPPER_POND_2 %d %s %d %.5f %.5f %.5f %.4f %.4f %d %.4f %s %s %.3f %.3f %.3f %d%n",
            System.currentTimeMillis(), instance, connected ? 1 : 0,
            x, z, heading, throttle, steering, selected, remaining,
            capture == null ? "-" : capture.id(), capture == null ? "-" : capture.status(),
            sensor(reading.ph()), sensor(reading.turbidity()), sensor(reading.temperature()), samples);
        Path next = null;
        try {
            next = Files.createTempFile(file.getParent(), ".pond-", ".tmp");
            Files.writeString(next, data, StandardCharsets.US_ASCII);
            Files.move(next, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            reportedFailure = false;
        } catch (IOException failure) {
            if (!reportedFailure) log.warn("Could not write AquaMapper 3D frame to {}", file, failure);
            reportedFailure = true;
        } finally {
            if (next != null) {
                try { Files.deleteIfExists(next); }
                catch (IOException failure) { log.debug("Could not remove pond temporary file {}", next, failure); }
            }
        }
    }

    private static double sensor(Double value) { return value == null ? -999 : value; }
}
