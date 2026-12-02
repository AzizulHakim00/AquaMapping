package com.aquamapper;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Repository
class SampleStore {
    static final ZoneId DISPLAY_ZONE = ZoneId.of("Asia/Dhaka");
    static final List<String> HARDWARE_CELLS = IntStream.range(0, 9)
        .mapToObj(i -> "%c%d".formatted('A' + i / 3, i % 3 + 1)).toList();
    static final List<String> CELLS = IntStream.range(0, 16)
        .mapToObj(i -> "%c%d".formatted('A' + i / 4, i % 4 + 1)).toList();
    private static final RowMapper<Sample> SAMPLE_ROW = (rs, row) -> new Sample(
        rs.getObject("id", UUID.class), rs.getObject("session_id", UUID.class), rs.getString("cell"),
        rs.getObject("captured_at", OffsetDateTime.class).toInstant(),
        rs.getObject("ph", Double.class), rs.getObject("turbidity", Double.class),
        rs.getObject("temperature", Double.class), rs.getString("source"),
        rs.getObject("ph_adc_mv", Double.class), rs.getObject("turbidity_adc_mv", Double.class));

    enum Metric {
        PH("ph"), TURBIDITY("turbidity"), TEMPERATURE("temperature");

        final String column;
        Metric(String column) { this.column = column; }

        static Metric from(String value) {
            for (Metric metric : values()) {
                if (metric.column.equals(value)) {
                    return metric;
                }
            }
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select a valid measurement.");
        }
    }

    record Session(UUID id, String name, Instant createdAt) {}
    record Reading(Double ph, Double turbidity, Double temperature, Double phMv, Double turbidityMv) {}
    record Sample(UUID id, UUID sessionId, String cell, Instant capturedAt, Double ph,
                  Double turbidity, Double temperature, String source, Double phMv, Double turbidityMv) {}
    record Cell(String cell, Double mean, long readings, long samples) {}
    record Summary(List<Cell> cells, Double min, Double max) {}
    record MapKey(UUID session, Metric metric, long revision) {}
    record Filter(String cell, LocalDate from, LocalDate to) {
        Filter {
            if (cell != null && !CELLS.contains(cell)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select a valid sampling point.");
            }
            if (from != null && to != null && to.isBefore(from)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The end date must be on or after the start date.");
            }
            if (List.of(from == null ? 2000 : from.getYear(), to == null ? 2000 : to.getYear())
                    .stream().anyMatch(year -> year < 1970 || year > 9999)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select a date from 1970 to 9999.");
            }
        }
    }

    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final String source;
    private final Cache<MapKey, Summary> summaries = Caffeine.newBuilder()
        .maximumSize(250).expireAfterWrite(Duration.ofMinutes(1)).build();

    SampleStore(JdbcTemplate db, TransactionTemplate transactions,
                @Value("${aquamapper.source:SIMULATION}") String source) {
        this.db = db;
        this.transactions = transactions;
        this.source = source;
    }

    List<Session> sessions() {
        return db.query("SELECT id, name, created_at FROM sampling_sessions WHERE source = ? ORDER BY created_at DESC, id",
            (rs, row) -> new Session(rs.getObject(1, UUID.class), rs.getString(2),
                rs.getObject(3, OffsetDateTime.class).toInstant()), source);
    }

    Session createSession(String name) {
        String clean = name == null ? "" : name.strip();
        if (clean.isBlank() || clean.length() > 60 || clean.codePoints().anyMatch(Character::isISOControl)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter a session name of 1 to 60 characters.");
        }
        Session session = new Session(UUID.randomUUID(), clean, Instant.now());
        db.update("INSERT INTO sampling_sessions (id, name, created_at, source) VALUES (?, ?, ?, ?)",
            session.id(), session.name(), utc(session.createdAt()), source);
        return session;
    }

    void requireSession(UUID id) {
        revision(id);
    }

    private long revision(UUID id) {
        return db.query("SELECT revision FROM sampling_sessions WHERE id = ? AND source = ?", (rs, row) -> rs.getLong(1), id, source)
            .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Session not found."));
    }

    Sample find(UUID id) {
        return db.query("SELECT * FROM samples WHERE id = ? AND source = ?", SAMPLE_ROW, id, source).stream().findFirst().orElse(null);
    }

    void save(Sample sample) {
        transactions.executeWithoutResult(status -> {
            db.update("""
                INSERT INTO samples (id, session_id, cell, captured_at, ph, turbidity, temperature, source, ph_adc_mv, turbidity_adc_mv)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, sample.id(), sample.sessionId(), sample.cell(), utc(sample.capturedAt()),
                sample.ph(), sample.turbidity(), sample.temperature(), sample.source(), sample.phMv(), sample.turbidityMv());
            db.update("UPDATE sampling_sessions SET revision = revision + 1 WHERE id = ?", sample.sessionId());
        });
        summaries.asMap().keySet().removeIf(key -> key.session().equals(sample.sessionId()));
    }

    Summary summary(UUID session, Metric metric) {
        return summaries.get(new MapKey(session, metric, revision(session)), this::loadSummary);
    }

    private Summary loadSummary(MapKey key) {
        String column = key.metric().column;
        String sql = "SELECT cell, AVG(" + column + "), COUNT(" + column + "), COUNT(*) FROM samples WHERE session_id = ? GROUP BY cell";
        Map<String, Cell> cells = db.query(sql, (rs, row) -> new Cell(rs.getString(1),
            rs.getObject(2, Double.class), rs.getLong(3), rs.getLong(4)), key.session())
            .stream().collect(Collectors.toMap(Cell::cell, cell -> cell));
        List<Cell> ordered = (source.equals("ESP32") ? HARDWARE_CELLS : CELLS).stream().map(cell -> cells.getOrDefault(cell, new Cell(cell, null, 0, 0))).toList();
        var means = ordered.stream().map(Cell::mean).filter(java.util.Objects::nonNull).toList();
        return new Summary(ordered, means.stream().min(Double::compare).orElse(null),
            means.stream().max(Double::compare).orElse(null));
    }

    List<Sample> records(UUID session, Filter filter, int limit, int offset) {
        requireSession(session);
        List<Object> parameters = new ArrayList<>();
        parameters.add(session);
        StringBuilder sql = new StringBuilder("SELECT * FROM samples WHERE session_id = ?");
        if (filter.cell() != null) {
            sql.append(" AND cell = ?");
            parameters.add(filter.cell());
        }
        if (filter.from() != null) {
            sql.append(" AND captured_at >= ?");
            parameters.add(filter.from().atStartOfDay(DISPLAY_ZONE).toOffsetDateTime());
        }
        if (filter.to() != null) {
            sql.append(" AND captured_at < ?");
            parameters.add(filter.to().plusDays(1).atStartOfDay(DISPLAY_ZONE).toOffsetDateTime());
        }
        sql.append(" ORDER BY captured_at DESC, id");
        if (limit > 0) {
            sql.append(" LIMIT ? OFFSET ?");
            parameters.add(limit);
            parameters.add(offset);
        }
        return db.query(sql.toString(), SAMPLE_ROW, parameters.toArray());
    }

    private OffsetDateTime utc(Instant time) {
        return time.atOffset(ZoneOffset.UTC);
    }
}
