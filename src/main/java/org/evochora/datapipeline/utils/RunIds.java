package org.evochora.datapipeline.utils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The identifier of a simulation run: how it is made, the start it states, the order of runs by
 * it, the short name shown for it, and how it is found at the end of a name.
 * <p>
 * <strong>Format.</strong> A run id is the local date and time of the run's start in the pattern
 * {@code yyyyMMdd-HHmmssSS} - the last two digits are hundredths of a second - followed by a hyphen
 * and a random UUID, for example {@code 20251201-14302555-550e8400-e29b-41d4-a716-446655440000}.
 * The date and time are those of the JVM's default time zone, both when an id is made and when its
 * start is read back.
 * <p>
 * In the node's Java code and in the pages the node serves, this class is the one place that knows
 * the format: everything else makes, reads, orders and names run ids through it, and the pages show
 * the {@link #label} the node hands them with each run.
 */
public final class RunIds {

    /** The pattern of the start at the front of a run id. */
    private static final DateTimeFormatter START = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmssSS");

    /** How many characters the start at the front of a run id takes. */
    private static final int START_LENGTH = "yyyyMMdd-HHmmssSS".length();

    /**
     * Orders run ids by the start they state, the newest first.
     * <p>
     * Ids that state the same start are ordered by their text, descending. Ids that state no start
     * come after all others, among themselves by their text, descending too. The order is
     * therefore total and the same on every call.
     */
    public static final Comparator<String> NEWEST_FIRST = Comparator
        .<String, Instant>comparing(runId -> startTime(runId).orElse(null),
            Comparator.nullsLast(Comparator.reverseOrder()))
        .thenComparing(Comparator.reverseOrder());

    /** A run id in the format, with its date, its time and its UUID as groups. */
    private static final Pattern RUN_ID = Pattern.compile("^(\\d{8})-(\\d{8})-([0-9a-fA-F-]+)$");

    /** A name that ends with an underscore and a run id, the run id as a group. */
    private static final Pattern NAME_ENDING_IN_RUN_ID = Pattern.compile(".*_([0-9]{8}-[0-9]{8}-[a-f0-9-]{36})$");

    private RunIds() {
    }

    /**
     * Makes the id of a run that starts now.
     *
     * @return A new run id
     */
    public static String create() {
        return LocalDateTime.now().format(START) + "-" + UUID.randomUUID();
    }

    /**
     * Returns the short name shown for a run: the date and the time of seconds its id begins with,
     * and the last four characters of its UUID, such as {@code 2026-11-30/10:36:04-27cc}.
     * <p>
     * It is built from the characters of the id, without reading the time in any zone.
     *
     * @param runId The run id
     * @return The short name; the id itself for an id that does not have the format
     * @throws NullPointerException if the run id is null
     */
    public static String label(String runId) {
        Objects.requireNonNull(runId, "runId");
        Matcher matcher = RUN_ID.matcher(runId);
        if (!matcher.matches()) {
            return runId;
        }
        String date = matcher.group(1);
        String time = matcher.group(2);
        String uuid = matcher.group(3).replace("-", "");
        return date.substring(0, 4) + "-" + date.substring(4, 6) + "-" + date.substring(6, 8)
            + "/" + time.substring(0, 2) + ":" + time.substring(2, 4) + ":" + time.substring(4, 6)
            + "-" + uuid.substring(Math.max(0, uuid.length() - 4));
    }

    /**
     * Finds the run id a name ends with, after an underscore, as the names of the topics of a run
     * are built.
     *
     * @param name The name
     * @return The run id; empty where the name does not end with an underscore and a run id
     */
    public static Optional<String> atEndOf(String name) {
        Matcher matcher = NAME_ENDING_IN_RUN_ID.matcher(name);
        return matcher.matches() ? Optional.of(matcher.group(1)) : Optional.empty();
    }

    /**
     * Reads the start a run id states.
     *
     * @param runId The run id
     * @return The start, read in the JVM's default time zone; empty for an id that does not begin
     *         with a start in the format of a run id
     * @throws NullPointerException if the run id is null
     */
    public static Optional<Instant> startTime(String runId) {
        Objects.requireNonNull(runId, "runId");
        if (runId.length() < START_LENGTH) {
            return Optional.empty();
        }
        try {
            LocalDateTime start = LocalDateTime.parse(runId.substring(0, START_LENGTH), START);
            return Optional.of(start.atZone(ZoneId.systemDefault()).toInstant());
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }
}
