package org.evochora.datapipeline.utils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The identifier of a simulation run: how it is made, the start and the name it states, the order
 * of runs by it, the short name shown for it, and how it is found at the end of a name.
 * <p>
 * <strong>Format.</strong> A run id is the date and time of the run's start in UTC in the pattern
 * {@code yyyyMMdd-HHmmssSS} - the last two digits are hundredths of a second - followed by a hyphen
 * and the name of the run, for example {@code 20251201-14302555-my-run}. The date and time are
 * those of UTC both when an id is made and when its start is read back.
 * <p>
 * <strong>Name.</strong> The name of a run consists of the lower-case letters {@code a-z}, digits
 * and hyphens, at least one and at most {@value #MAX_NAME_LENGTH} characters. A name that breaks
 * this rule is rejected, never changed to fit it. A run that is given no name gets a generated
 * one: a random UUID in its usual text form, such as
 * {@code 20251201-14302555-550e8400-e29b-41d4-a716-446655440000}.
 * <p>
 * In the node's Java code and in the pages the node serves, this class is the one place that knows
 * the format: everything else makes, reads, orders and names run ids through it, and the pages show
 * the {@link #label} the node hands them with each run.
 */
public final class RunIds {

    /** The most characters a name of a run may have. */
    public static final int MAX_NAME_LENGTH = 40;

    /** The pattern of the start at the front of a run id, read and written in UTC. */
    private static final DateTimeFormatter START = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmssSS");

    /** How many characters the start at the front of a run id takes. */
    private static final int START_LENGTH = "yyyyMMdd-HHmmssSS".length();

    /** What a name of a run consists of. */
    private static final Pattern NAME = Pattern.compile("[a-z0-9-]{1," + MAX_NAME_LENGTH + "}");

    /** A generated name: a UUID in its usual text form. */
    private static final Pattern GENERATED_NAME =
        Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    /** How many characters the label of a run with a generated name takes. */
    private static final int LABEL_LENGTH = "yyyy-MM-dd/HH:mm:ss-xxxx".length();

    /** What stands in the middle of a name that is shortened for its label. */
    private static final String ELLIPSIS = "...";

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

    private RunIds() {
    }

    /**
     * Makes the id of a run that starts now and is given no name: its name is generated.
     *
     * @return A new run id
     */
    public static String create() {
        return of(Instant.now(), UUID.randomUUID().toString());
    }

    /**
     * Makes the id of a run from its start and its name.
     *
     * @param start The start of the run; written in UTC to the hundredth of a second
     * @param name  The name of the run
     * @return The run id
     * @throws NullPointerException     if the start is null
     * @throws IllegalArgumentException if the name breaks the rule of a name, see
     *                                  {@link #requireValidName(String)}
     */
    public static String of(Instant start, String name) {
        Objects.requireNonNull(start, "start");
        requireValidName(name);
        return LocalDateTime.ofInstant(start, ZoneOffset.UTC).format(START) + "-" + name;
    }

    /**
     * Says whether a text is a valid name of a run: lower-case letters {@code a-z}, digits and
     * hyphens, at least one and at most {@value #MAX_NAME_LENGTH} characters.
     *
     * @param name The text
     * @return Whether it is a valid name; false for null
     */
    private static boolean isValidName(String name) {
        return name != null && NAME.matcher(name).matches();
    }

    /**
     * Rejects a text that is no valid name of a run.
     *
     * @param name The text
     * @throws IllegalArgumentException if the text is no valid name; the message states the rule
     *                                  and the text
     */
    public static void requireValidName(String name) {
        if (!isValidName(name)) {
            throw new IllegalArgumentException("Not a valid name of a run: '" + name
                + "'; a name consists of the lower-case letters a-z, digits and hyphens, 1 to "
                + MAX_NAME_LENGTH + " characters");
        }
    }

    /**
     * Reads the name a run id states.
     *
     * @param runId The run id
     * @return The name; empty for a text that is no run id, that is no start in the format of a
     *         run id followed by a hyphen and a valid name
     * @throws NullPointerException if the run id is null
     */
    public static Optional<String> nameOf(String runId) {
        Objects.requireNonNull(runId, "runId");
        if (runId.length() <= START_LENGTH + 1 || runId.charAt(START_LENGTH) != '-' || startTime(runId).isEmpty()) {
            return Optional.empty();
        }
        String name = runId.substring(START_LENGTH + 1);
        return isValidName(name) ? Optional.of(name) : Optional.empty();
    }

    /**
     * Returns the short name shown for a run.
     * <p>
     * For a run with a generated name it is the date and the time of seconds its id begins with,
     * and the last four characters of its UUID, such as {@code 2026-11-30/10:36:04-27cc}. For a run
     * with a given name it is the name; a name longer than the label of a generated name is
     * shortened to that length, its middle replaced by three dots, so that its beginning and its
     * end stay readable.
     * <p>
     * It is built from the characters of the id, without reading the time in any zone.
     *
     * @param runId The run id
     * @return The short name; the id itself for a text that is no run id
     * @throws NullPointerException if the run id is null
     */
    public static String label(String runId) {
        Optional<String> name = nameOf(runId);
        if (name.isEmpty()) {
            return runId;
        }
        if (GENERATED_NAME.matcher(name.get()).matches()) {
            String date = runId.substring(0, 8);
            String time = runId.substring(9, START_LENGTH);
            return date.substring(0, 4) + "-" + date.substring(4, 6) + "-" + date.substring(6, 8)
                + "/" + time.substring(0, 2) + ":" + time.substring(2, 4) + ":" + time.substring(4, 6)
                + "-" + name.get().substring(name.get().length() - 4);
        }
        return shortened(name.get());
    }

    /**
     * Shortens a given name to the length of the label of a generated name, keeping its beginning
     * and its end and putting three dots between them. The two share what the dots leave, the
     * beginning getting the odd character. A name that fits is returned as it is.
     */
    private static String shortened(String name) {
        if (name.length() <= LABEL_LENGTH) {
            return name;
        }
        int kept = LABEL_LENGTH - ELLIPSIS.length();
        int head = (kept + 1) / 2;
        int tail = kept - head;
        return name.substring(0, head) + ELLIPSIS + name.substring(name.length() - tail);
    }

    /**
     * Finds the run id a name ends with, after an underscore, as the names of the topics of a run
     * are built.
     *
     * @param name The name
     * @return The run id; empty where the name does not end with an underscore and a run id
     */
    public static Optional<String> atEndOf(String name) {
        int underscore = name.lastIndexOf('_');
        if (underscore < 0) {
            return Optional.empty();
        }
        String candidate = name.substring(underscore + 1);
        return nameOf(candidate).isPresent() ? Optional.of(candidate) : Optional.empty();
    }

    /**
     * Reads the start a run id states.
     *
     * @param runId The run id
     * @return The start, read in UTC; empty for an id that does not begin with a start in the
     *         format of a run id
     * @throws NullPointerException if the run id is null
     */
    public static Optional<Instant> startTime(String runId) {
        Objects.requireNonNull(runId, "runId");
        if (runId.length() < START_LENGTH) {
            return Optional.empty();
        }
        try {
            LocalDateTime start = LocalDateTime.parse(runId.substring(0, START_LENGTH), START);
            return Optional.of(start.toInstant(ZoneOffset.UTC));
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }
}
