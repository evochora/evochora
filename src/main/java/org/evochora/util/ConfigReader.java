package org.evochora.util;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigObject;
import com.typesafe.config.ConfigOrigin;
import com.typesafe.config.ConfigRenderOptions;
import com.typesafe.config.ConfigValue;
import com.typesafe.config.ConfigValueFactory;
import com.typesafe.config.ConfigValueType;

/**
 * Reads the settings of a component from its configuration, for the class that holds the
 * component's settings as fields and is built once at startup.
 * <p>
 * A setting has its default in {@code reference.conf} and none in the code, so a setting that is
 * missing is an error of the configuration. Every {@code required} method here fails for a missing
 * setting.
 * <p>
 * Every fault is an {@link InvalidConfigurationException} whose message is one line: the owner of
 * the settings, where the reader has one, the setting by its full path from the reader's block, what
 * is wrong with it, and the file and line of the value, such as {@code environment strategy: setting
 * 'compression.level' must be an integer, but was "high" (/data/evochora.conf: 12)}. The file and
 * line stand there only when the value comes from a single line of a file or of a resource of the
 * class path, which is named by its name. A missing setting has none.
 * <p>
 * The settings of an entry of the configuration, a resource, a service or a process, are read by a
 * reader without an owner: whoever builds the entry puts its kind and its name before the message.
 * A part within an entry, such as the strategy of a database, and a block above the entries have an
 * owner, which says what they are and, among several of a kind, which one.
 * <p>
 * A setting is optional only where its absence has a meaning of its own, as a card without an
 * upper bound of its points has. A value that would otherwise stand in the code is no reason: it
 * stands in {@code reference.conf}, and the setting is required. An optional setting is read
 * through {@link #optional(String, Function)}, which returns an empty value for a missing setting and
 * reads a present one with the method for its type.
 * <p>
 * A reader built with the keys its block knows rejects every other key of the block at once, with
 * a message that names the key, where it was set and the keys the block knows. The check holds for
 * the keys directly in the block. A settings class builds its reader this way and reads a nested
 * block through {@link #block(String, Keys)}, which checks the keys of that block in the same way;
 * its keys are then single keys. A nested block whose keys are names the user chooses and whose
 * values are entries of one form is read through {@link #entries(String, Function, Keys)}, which
 * gives a reader for each entry that checks its keys in the same way, or through
 * {@link #entry(String, String, String, Keys)} for the one entry of a given name. A list of blocks of
 * one form is read through {@link #elements(String, Keys)}, which gives a reader for each block that
 * names it by its place in the list, such as {@code organisms[2]}. Any other nested block whose
 * keys are names the user chooses is taken as it stands through {@link #freeBlock(String)}, and so
 * is a block whose keys another class checks.
 * A key that begins with {@code x-} passes every check: it belongs to whoever writes the configuration and holds a value of theirs that several entries of
 * the block refer to, and no code reads it. A reader built without known keys checks no key, and a key given
 * to it may also be a path into a nested block, such as {@code memory-estimate.cell-occupancy}.
 * <p>
 * A setting whose value is {@code null} counts as missing.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 */
public final class ConfigReader {

    /** The beginning of a key that belongs to whoever writes the configuration and passes every check. */
    private static final String WRITER_KEY_PREFIX = "x-";

    /** The types of the values the configuration library reads as a string. */
    private static final Set<ConfigValueType> SINGLE_VALUES =
        Set.of(ConfigValueType.STRING, ConfigValueType.NUMBER, ConfigValueType.BOOLEAN);

    /** A size that ends in the letters of a unit; whether there is such a unit, the configuration library decides. */
    private static final Pattern SIZE_WITH_UNIT = Pattern.compile(".*\\d\\s*[A-Za-z]+\\s*");

    /** A duration that is a whole number with a unit; whether there is such a unit, the configuration library decides. */
    private static final Pattern WHOLE_DURATION = Pattern.compile("([+-]?\\d+)\\s*([A-Za-z]+)");

    /** The longest duration in milliseconds: the library reads a duration as a long of nanoseconds. */
    private static final long LONGEST_DURATION_MS = TimeUnit.NANOSECONDS.toMillis(Long.MAX_VALUE);

    /** What every message begins with: the owner with a colon, or nothing for a reader without one. */
    private final String messagePrefix;
    private final String pathPrefix;
    private final Config config;

    /**
     * Creates the reader for the settings of an entry, which accepts only the keys the entry knows.
     * Its messages name no owner: whoever builds the entry names it.
     *
     * @param config the configuration the settings are read from; must not be null
     * @param knownKeys the keys the block may hold directly; must not be null
     * @return the reader
     * @throws InvalidConfigurationException if the block holds a key that is not one of {@code
     *                                       knownKeys} and does not begin with {@code x-}, a key whose
     *                                       value is {@code null} included; the message names the first
     *                                       such key in sorted order and the known keys
     */
    public static ConfigReader ofEntry(Config config, Keys knownKeys) {
        return new ConfigReader("", "", config).checkKeys(knownKeys);
    }

    /**
     * Creates the reader for the settings of a part or of a block above the entries, which accepts
     * only the keys the part or block knows.
     *
     * @param name the name of the part or block the settings belong to, as the messages name it, for
     *             example {@code environment strategy}; must not be null
     * @param config the configuration the settings are read from; must not be null
     * @param knownKeys the keys the block may hold directly; must not be null
     * @return the reader
     * @throws InvalidConfigurationException if the block holds a key that is not one of {@code
     *                                       knownKeys} and does not begin with {@code x-}, a key whose
     *                                       value is {@code null} included; the message names the part
     *                                       or block, the first such key in sorted order and the known
     *                                       keys
     */
    public static ConfigReader named(String name, Config config, Keys knownKeys) {
        return namedWithoutKeyCheck(name, config).checkKeys(knownKeys);
    }

    /**
     * Creates the reader for the settings of a part or of a block above the entries that does not
     * reject unknown keys yet: the block may hold keys nothing reads.
     *
     * @param name the name of the part or block the settings belong to, as the messages name it, for
     *             example {@code environment strategy}; must not be null
     * @param config the configuration the settings are read from; must not be null
     * @return the reader
     */
    public static ConfigReader namedWithoutKeyCheck(String name, Config config) {
        return new ConfigReader(name + ": ", "", config);
    }

    private ConfigReader(String messagePrefix, String pathPrefix, Config config) {
        this.messagePrefix = messagePrefix;
        this.pathPrefix = pathPrefix;
        this.config = config;
    }

    /**
     * Returns a reader for the nested block under a key, which accepts only the keys that block
     * knows. Its messages name the owner of this reader and a setting by its full path from
     * this reader's block, such as {@code journal-retention.enabled}.
     *
     * @param key the key of the nested block
     * @param knownKeys the keys the nested block may hold directly; must not be null
     * @return the reader of the nested block
     * @throws InvalidConfigurationException if the block is missing or no block, or if it holds a key
     *                                       that is not one of {@code knownKeys} and does not begin
     *                                       with {@code x-}; the message names the setting
     */
    public ConfigReader block(String key, Keys knownKeys) {
        return new ConfigReader(messagePrefix, pathOf(key) + ".", freeBlock(key)).checkKeys(knownKeys);
    }

    /**
     * Reads a required boolean setting.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws InvalidConfigurationException if the setting is missing or of another type; the message
     *                                       names the setting
     */
    public boolean requiredBoolean(String key) {
        return required(key, "a boolean", config::getBoolean);
    }

    /**
     * Reads a required int setting.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws InvalidConfigurationException if the setting is missing or of another type; the message
     *                                       names the setting
     */
    public int requiredInt(String key) {
        return (int) requiredInteger(key, Integer.MIN_VALUE, Integer.MAX_VALUE);
    }

    /**
     * Reads a required int setting that has a lower bound.
     *
     * @param key the key of the setting
     * @param min the smallest value the setting may have
     * @return the value of the setting
     * @throws InvalidConfigurationException if the setting is missing, of another type or smaller than
     *                                       {@code min}; the message names the setting and, for a value
     *                                       that is too small, the bound and the value
     */
    public int requiredInt(String key, int min) {
        int value = requiredInt(key);
        if (value < min) {
            throw invalid(key, "must be at least " + min + ", but was " + value);
        }
        return value;
    }

    /**
     * Reads a required int setting that has a lower and an upper bound.
     *
     * @param key the key of the setting
     * @param min the smallest value the setting may have
     * @param max the greatest value the setting may have
     * @return the value of the setting
     * @throws InvalidConfigurationException if the setting is missing, of another type, smaller than
     *                                       {@code min} or greater than {@code max}; the message names
     *                                       the setting and, for a value out of bounds, the bound and
     *                                       the value
     */
    public int requiredInt(String key, int min, int max) {
        int value = requiredInt(key, min);
        if (value > max) {
            throw invalid(key, "must be at most " + max + ", but was " + value);
        }
        return value;
    }

    /**
     * Reads a required long setting.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws InvalidConfigurationException if the setting is missing or of another type; the message
     *                                       names the setting
     */
    public long requiredLong(String key) {
        return requiredInteger(key, Long.MIN_VALUE, Long.MAX_VALUE);
    }

    /**
     * Reads a required long setting that has a lower bound.
     *
     * @param key the key of the setting
     * @param min the smallest value the setting may have
     * @return the value of the setting
     * @throws InvalidConfigurationException if the setting is missing, of another type or smaller than
     *                                       {@code min}; the message names the setting and, for a value
     *                                       that is too small, the bound and the value
     */
    public long requiredLong(String key, long min) {
        long value = requiredLong(key);
        if (value < min) {
            throw invalid(key, "must be at least " + min + ", but was " + value);
        }
        return value;
    }

    /**
     * Reads a required size that has a lower bound, written with a unit, such as {@code 256MB} or
     * {@code 20MiB}, or as a number of bytes. A size with a unit may have a fraction, such as {@code
     * 1.5GiB}; what it holds beyond whole bytes is left out.
     *
     * @param key the key of the setting
     * @param min the smallest size the setting may have, in bytes
     * @return the size in bytes
     * @throws InvalidConfigurationException if the setting is missing, no size or smaller than {@code
     *                                       min}; the message names the setting and the size as it is
     *                                       written and, for one that is too small, the bound
     */
    public long requiredBytes(String key, long min) {
        long value = bytes(key);
        if (value < min) {
            throw invalid(key, "must be at least " + min + ", but was " + config.getString(key));
        }
        return value;
    }

    /**
     * Reads a required size that has a lower and an upper bound, written as {@link #requiredBytes(String,
     * long)} reads it.
     *
     * @param key the key of the setting
     * @param min the smallest size the setting may have, in bytes
     * @param max the greatest size the setting may have, in bytes
     * @return the size in bytes
     * @throws InvalidConfigurationException if the setting is missing, no size, smaller than {@code min}
     *                                       or greater than {@code max}; the message names the setting
     *                                       and the size as it is written and, for one out of bounds,
     *                                       the bound
     */
    public long requiredBytes(String key, long min, long max) {
        long value = requiredBytes(key, min);
        if (value > max) {
            throw invalid(key, "must be at most " + max + ", but was " + config.getString(key));
        }
        return value;
    }

    /**
     * Reads a required duration that has a lower bound, written as a whole number with a unit, such as
     * {@code 30s}, {@code 500ms} or {@code 5 minutes}. Only {@code 0} may stand without a unit. No
     * duration may be longer than a {@code long} holds in nanoseconds, so that the value can be converted
     * to any unit.
     *
     * @param key the key of the setting
     * @param min the shortest duration the setting may have, in milliseconds
     * @return the duration in milliseconds
     * @throws InvalidConfigurationException if the setting is missing, no duration, a number without a
     *                                       unit other than {@code 0}, no whole number, no whole number of
     *                                       milliseconds, shorter than {@code min} or too long; the
     *                                       message names the setting and the duration as it is written
     *                                       and, for one out of bounds, the bound
     */
    public long requiredDuration(String key, long min) {
        return requiredDuration(key, min, LONGEST_DURATION_MS);
    }

    /**
     * Reads a required duration that has a lower and an upper bound, written as {@link
     * #requiredDuration(String, long)} reads it.
     *
     * @param key the key of the setting
     * @param min the shortest duration the setting may have, in milliseconds
     * @param max the longest duration the setting may have, in milliseconds
     * @return the duration in milliseconds
     * @throws InvalidConfigurationException if the setting is missing, no duration, a number without a
     *                                       unit other than {@code 0}, no whole number, no whole number of
     *                                       milliseconds, shorter than {@code min} or longer than {@code
     *                                       max}; the message names the setting and the duration as it is
     *                                       written and, for one out of bounds, the bound
     */
    public long requiredDuration(String key, long min, long max) {
        return requiredDuration(key, TimeUnit.MILLISECONDS, min, max);
    }

    /**
     * Reads a required duration that has a lower bound and must be a whole number of a longer unit than
     * milliseconds, for a value that is used where nothing shorter can be expressed. It is written as
     * {@link #requiredDuration(String, long)} reads it; the messages give the bound in that unit.
     *
     * @param key the key of the setting
     * @param wholeUnit the unit the duration must be a whole number of: {@link TimeUnit#SECONDS}
     * @param min the shortest duration the setting may have, in milliseconds
     * @return the duration in milliseconds
     * @throws InvalidConfigurationException if {@link #requiredDuration(String, long)} refuses the setting
     *                                       or it is no whole number of {@code wholeUnit}; the message
     *                                       names the setting and the duration as it is written
     */
    public long requiredDuration(String key, TimeUnit wholeUnit, long min) {
        return requiredDuration(key, wholeUnit, min, LONGEST_DURATION_MS);
    }

    /**
     * Reads a required duration that has a lower and an upper bound and must be a whole number of a longer
     * unit than milliseconds, as {@link #requiredDuration(String, TimeUnit, long)} reads it.
     *
     * @param key the key of the setting
     * @param wholeUnit the unit the duration must be a whole number of: {@link TimeUnit#SECONDS}
     * @param min the shortest duration the setting may have, in milliseconds
     * @param max the longest duration the setting may have, in milliseconds
     * @return the duration in milliseconds
     * @throws InvalidConfigurationException if {@link #requiredDuration(String, long, long)} refuses the
     *                                       setting or it is no whole number of {@code wholeUnit}; the
     *                                       message names the setting and the duration as it is written
     */
    public long requiredDuration(String key, TimeUnit wholeUnit, long min, long max) {
        String symbol = switch (wholeUnit) {
            case MILLISECONDS -> "ms";
            case SECONDS -> "s";
            default -> throw new IllegalArgumentException("A duration is read in whole milliseconds or seconds, not in "
                + wholeUnit);
        };
        long nanos = nanos(key);
        String written = ", but was " + config.getString(key);
        // The library cuts a duration that is too long down to one of these two
        boolean cut = nanos == Long.MAX_VALUE || nanos == Long.MIN_VALUE;
        if (!cut && nanos % TimeUnit.MILLISECONDS.toNanos(1) != 0) {
            throw invalid(key, "must be a whole number of milliseconds" + written);
        }
        long value = TimeUnit.NANOSECONDS.toMillis(nanos);
        if (value < min) {
            throw invalid(key, "must be at least " + wholeUnit.convert(min, TimeUnit.MILLISECONDS) + symbol + written);
        }
        if (!cut && nanos % wholeUnit.toNanos(1) != 0) {
            throw invalid(key, "must be a whole number of " + wholeUnit.name().toLowerCase(Locale.ROOT) + written);
        }
        if (cut || value > max) {
            throw invalid(key, "must be at most " + wholeUnit.convert(max, TimeUnit.MILLISECONDS) + symbol + written);
        }
        return value;
    }

    /**
     * Reads a required double setting.
     *
     * @param key the key of the setting
     * @return the value of the setting, a finite number
     * @throws InvalidConfigurationException if the setting is missing, of another type, infinite or no
     *                                       number ({@code NaN}); the message names the setting
     */
    public double requiredDouble(String key) {
        double value = required(key, "a number", config::getDouble);
        if (!Double.isFinite(value)) {
            throw invalid(key, "must be a finite number, but was " + value);
        }
        return value;
    }

    /**
     * Reads a required double setting that has a lower bound, which is a whole number.
     *
     * @param key the key of the setting
     * @param min the smallest value the setting may have
     * @return the value of the setting
     * @throws InvalidConfigurationException if the setting is missing, of another type, not finite or
     *                                       smaller than {@code min}; the message names the setting and,
     *                                       for a value that is too small, the bound and the value
     */
    public double requiredDouble(String key, int min) {
        double value = requiredDouble(key);
        if (value < min) {
            throw invalid(key, "must be at least " + min + ", but was " + value);
        }
        return value;
    }

    /**
     * Reads a required double setting that has a lower and an upper bound, which are whole numbers.
     *
     * @param key the key of the setting
     * @param min the smallest value the setting may have
     * @param max the greatest value the setting may have
     * @return the value of the setting
     * @throws InvalidConfigurationException if the setting is missing, of another type, not finite,
     *                                       smaller than {@code min} or greater than {@code max}; the
     *                                       message names the setting and, for a value out of bounds, the
     *                                       bound and the value
     */
    public double requiredDouble(String key, int min, int max) {
        double value = requiredDouble(key, min);
        if (value > max) {
            throw invalid(key, "must be at most " + max + ", but was " + value);
        }
        return value;
    }

    /**
     * Reads a required string setting.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws InvalidConfigurationException if the setting is missing or of another type; the message
     *                                       names the setting
     */
    public String requiredString(String key) {
        return required(key, "a string", config::getString);
    }

    /**
     * Reads a required setting that names a class. The class is not loaded: that is a step of its
     * own, {@link ClassName#load(Class)}, which whoever builds the entry takes when its time has come.
     *
     * @param key the key of the setting
     * @return the name of the class
     * @throws InvalidConfigurationException if the setting is missing or of another type; the message
     *                                       names the setting
     */
    public ClassName requiredClassName(String key) {
        return new ClassName(this, key, requiredString(key));
    }

    /**
     * Reads a required list of strings. An empty list is a value like any other.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws InvalidConfigurationException if the setting is missing or of another type; the message
     *                                       names the setting
     */
    public List<String> requiredStringList(String key) {
        for (ConfigValue element : required(key, "a list of strings", config::getList)) {
            if (!SINGLE_VALUES.contains(element.valueType())) {
                throw invalid(key, "must be a list of strings, but was a list with " + shown(element));
            }
        }
        return config.getStringList(key);
    }

    /**
     * Reads a required list that puts the entries of a block of named entries into an order, such as the
     * order in which a help lists the commands. The list names entries in their order; the entries it does
     * not name follow the named ones in the alphabetical order of their names.
     *
     * @param key the key of the list
     * @param entriesKey the key of the block of entries, as the message for an unknown name gives it
     * @param entries the names of the entries of that block
     * @return the name of every entry once, in the order the list gives; unmodifiable
     * @throws InvalidConfigurationException if the list is missing or of another type, or names an entry
     *                                       that is not there or one twice; the message names the setting
     *                                       and, for an entry that is not there, the entries
     */
    public List<String> requiredEntryOrder(String key, String entriesKey, Set<String> entries) {
        List<String> order = new ArrayList<>(entriesNamed(key, entriesKey, entries));
        SortedSet<String> unnamed = new TreeSet<>(entries);
        order.forEach(unnamed::remove);
        order.addAll(unnamed);
        return List.copyOf(order);
    }

    /**
     * Reads a required list that selects entries of a block of named entries and puts them into an order,
     * such as the plugins a simulation runs. An entry the list does not name is not selected; an empty
     * list selects none.
     *
     * @param key the key of the list
     * @param entriesKey the key of the block of entries, as the message for an unknown name gives it
     * @param entries the names of the entries of that block
     * @return the names the list gives, in its order; unmodifiable
     * @throws InvalidConfigurationException if the list is missing or of another type, or names an entry
     *                                       that is not there or one twice; the message names the setting
     *                                       and, for an entry that is not there, the entries
     */
    public List<String> requiredEntrySelection(String key, String entriesKey, Set<String> entries) {
        return List.copyOf(entriesNamed(key, entriesKey, entries));
    }

    /** Reads a required list of names of entries, of which each has to be there and none may stand twice. */
    private Set<String> entriesNamed(String key, String entriesKey, Set<String> entries) {
        Set<String> names = new LinkedHashSet<>();
        for (String name : requiredStringList(key)) {
            if (!entries.contains(name)) {
                throw invalid(key, "names '" + name + "', which has no entry under " + pathOf(entriesKey) + ". Entries: "
                    + String.join(", ", new TreeSet<>(entries)));
            }
            if (!names.add(name)) {
                throw invalid(key, "names '" + name + "' twice");
            }
        }
        return names;
    }

    /**
     * Reads a required list of ints. An empty list is a value like any other.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws InvalidConfigurationException if the setting is missing or of another type; the message
     *                                       names the setting
     */
    public List<Integer> requiredIntList(String key) {
        return requiredIntegerList(key, Integer.MIN_VALUE, Integer.MAX_VALUE).stream().map(Long::intValue).toList();
    }

    /**
     * Reads a required list of longs. An empty list is a value like any other.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws InvalidConfigurationException if the setting is missing or of another type; the message
     *                                       names the setting
     */
    public List<Long> requiredLongList(String key) {
        return requiredIntegerList(key, Long.MIN_VALUE, Long.MAX_VALUE);
    }

    /**
     * Returns the block under a key as it stands, for a block whose keys are names the user
     * chooses, such as the names of the services of a pipeline, and for a block whose keys another
     * class checks, the one that receives the block. The reader does not look into the block: its
     * keys are not checked here, and what it holds is read by whoever receives it.
     *
     * @param key the key of the block
     * @return the block; it may be empty
     * @throws InvalidConfigurationException if the block is missing, {@code null} or no block; the
     *                                       message names the setting
     */
    public Config freeBlock(String key) {
        return required(key, "a block", config::getConfig);
    }

    /**
     * Returns a reader for each block of a list of blocks of one form, such as the organisms of a run,
     * in the order of the list. Each reader accepts only the keys a block of the list knows. Its
     * messages name the owner of this reader, where there is one, then the block by the path of the
     * list and its place in it, counted from 0, and a setting by its key in the block, such as {@code
     * organisms[2]: setting 'program' is missing}.
     *
     * @param key the key of the list
     * @param knownKeys the keys a block of the list may hold directly; must not be null
     * @return the readers of the blocks in the order of the list; empty if the list is empty
     * @throws InvalidConfigurationException if the list is missing or no list, if an element of it is no
     *                                       block, or if a block holds a key that is not one of {@code
     *                                       knownKeys} and does not begin with {@code x-}; the message
     *                                       names the list or the element
     */
    public List<ConfigReader> elements(String key, Keys knownKeys) {
        List<ConfigValue> elements = required(key, "a list of blocks", config::getList);
        List<ConfigReader> readers = new ArrayList<>(elements.size());
        for (int i = 0; i < elements.size(); i++) {
            String owner = ownerOfElement(key, i);
            readers.add(named(owner, elementBlock(elements.get(i), owner), knownKeys));
        }
        return readers;
    }

    /** What the messages call an element of a list: the owner of this reader and the element's place. */
    private String ownerOfElement(String key, int index) {
        return messagePrefix + pathOf(key) + "[" + index + "]";
    }

    /**
     * Returns the block an element of a list is.
     *
     * @throws InvalidConfigurationException if the element is no block
     */
    private static Config elementBlock(ConfigValue element, String owner) {
        if (!(element instanceof ConfigObject block)) {
            throw new InvalidConfigurationException(owner + ": the element must be a block, but was "
                + shown(element) + placeOf(element));
        }
        return block.toConfig();
    }

    /**
     * Reads a setting whose absence has a meaning of its own. A setting that is there is read by the
     * given method of this reader and refused as that method refuses it:
     * <pre>{@code
     * seed = reader.optional(SEED, reader::requiredLong);
     * fork = reader.optional(FORK, key -> reader.block(key, Fork.KEYS)).map(Fork::new);
     * }</pre>
     *
     * @param <T> the type of what the setting is read as
     * @param key the key of the setting
     * @param read reads the setting under the key it is given; it is not called for a missing setting
     * @return what {@code read} reads, or an empty value if the setting is missing
     * @throws InvalidConfigurationException if {@code read} refuses the setting
     */
    public <T> Optional<T> optional(String key, Function<String, T> read) {
        return config.hasPath(key) ? Optional.of(read.apply(key)) : Optional.empty();
    }

    /**
     * Returns a reader for each entry of a block whose keys are names the user chooses and whose
     * values are entries of one form, such as the switches of a command, in the alphabetical order
     * of the names. Each reader accepts only the keys an entry knows, and its messages name the
     * owner the given function gives for the entry and a setting by its key in the entry. An entry
     * whose value is {@code null} is not there and is left out.
     *
     * @param key the key of the block
     * @param ownerOfEntry gives the owner the messages of an entry name, from the name of the
     *                     entry, for example {@code name -> owner + ", switch '" + name + "'"}
     * @param knownKeys the keys an entry may hold directly; must not be null
     * @return the name and the reader of each entry, in the alphabetical order of the names; empty
     *         if the block is empty
     * @throws InvalidConfigurationException if the block is missing, {@code null} or no block, if an
     *                                       entry is no block, or if an entry holds a key that is not
     *                                       one of {@code knownKeys} and does not begin with {@code
     *                                       x-}; the message names the owner of this reader or of the
     *                                       entry, where there is one, and the setting
     */
    public List<Entry> entries(String key, Function<String, String> ownerOfEntry, Keys knownKeys) {
        ConfigObject block = freeBlock(key).root();
        List<Entry> entries = new ArrayList<>();
        for (String name : new TreeSet<>(block.keySet())) {
            ConfigValue value = block.get(name);
            if (value.valueType() == ConfigValueType.NULL) {
                continue;
            }
            entries.add(new Entry(name, entryReader(value, ownerOfEntry.apply(name), knownKeys)));
        }
        return entries;
    }

    /**
     * Returns the reader of one entry of a block whose keys are names the user chooses and whose
     * values are entries of one form, for a caller that needs the one entry it names and none of the
     * others: the other entries are not looked at, and a fault in one of them is not reported here.
     * The reader accepts only the keys an entry knows, and its messages name the given owner and a
     * setting by its key in the entry, as a reader of {@link #entries(String, Function, Keys)} does.
     *
     * @param key the key of the block
     * @param name the name of the entry, its key in the block; it may hold any character, a dot
     *             included
     * @param ownerOfEntry the owner the messages of the entry name, for example
     *                     {@code "Resource '" + name + "'"}
     * @param knownKeys the keys the entry may hold directly; must not be null
     * @return the reader of the entry, or an empty value if the block has no entry of that name or
     *         the entry is {@code null}
     * @throws InvalidConfigurationException if the block is missing, {@code null} or no block, if the
     *                                       entry is no block, or if it holds a key that is not one of
     *                                       {@code knownKeys} and does not begin with {@code x-}; the
     *                                       message names the owner of this reader or of the entry,
     *                                       where there is one, and the setting
     */
    public Optional<ConfigReader> entry(String key, String name, String ownerOfEntry, Keys knownKeys) {
        ConfigValue value = freeBlock(key).root().get(name);
        if (value == null || value.valueType() == ConfigValueType.NULL) {
            return Optional.empty();
        }
        return Optional.of(entryReader(value, ownerOfEntry, knownKeys));
    }

    /**
     * Returns the reader of an entry of a block of entries, which accepts only the keys an entry
     * knows.
     *
     * @throws InvalidConfigurationException if the entry is no block, or it holds a key it does not
     *                                       know
     */
    private static ConfigReader entryReader(ConfigValue value, String ownerOfEntry, Keys knownKeys) {
        if (!(value instanceof ConfigObject entry)) {
            throw new InvalidConfigurationException(ownerOfEntry + ": the entry must be a block, but was "
                + shown(value) + placeOf(value));
        }
        return named(ownerOfEntry, entry.toConfig(), knownKeys);
    }

    /**
     * Reads the names of the entries of an optional block whose keys are names the user chooses
     * and whose entries may be of any form, for a block whose absence has a meaning of its own. The
     * entries themselves are not read; an entry whose value is {@code null} is not there and is left
     * out.
     *
     * @param key the key of the block
     * @return the names of the entries in alphabetical order, which may be none, or an empty value
     *         if the block is missing
     * @throws InvalidConfigurationException if the value under the key is not a block; the message
     *                                       names the setting
     */
    public Optional<List<String>> optionalEntryNames(String key) {
        if (!config.hasPath(key)) {
            return Optional.empty();
        }
        ConfigValue value = config.getValue(key);
        if (!(value instanceof ConfigObject block)) {
            throw invalid(key, "must be a block of named entries, but was " + shown(value));
        }
        return Optional.of(new TreeSet<>(block.keySet()).stream()
            .filter(name -> block.get(name).valueType() != ConfigValueType.NULL)
            .toList());
    }

    /**
     * Reads an optional setting of any type, for a setting whose absence has a meaning of its own
     * and whose value may be a string, a number, a boolean, a list or a block. The value is returned
     * as the configuration holds it; whoever receives it decides what it means.
     *
     * @param key the key of the setting
     * @return the value of the setting, or an empty value if the setting is missing
     */
    public Optional<ConfigValue> optionalValue(String key) {
        return config.hasPath(key) ? Optional.of(config.getValue(key)) : Optional.empty();
    }

    /**
     * Returns the exception for a setting whose value breaks a rule that only the class that holds the
     * settings knows, such as a comparison with another setting. The caller throws it.
     *
     * @param key the key of the setting
     * @param fault what is wrong with the value, as the end of a sentence that begins with the
     *              setting, for example {@code must be an absolute path, but was data}
     * @return the exception; its message names the owner, where there is one, and the setting,
     *         followed by {@code fault} and, where the setting is present, the file and line of the
     *         value
     */
    public InvalidConfigurationException invalid(String key, String fault) {
        return new InvalidConfigurationException(messagePrefix + "setting '" + pathOf(key) + "' " + fault
            + (config.hasPath(key) ? placeOf(config.getValue(key)) : ""));
    }

    /** Returns this reader after making sure that its block holds only keys it knows. */
    private ConfigReader checkKeys(Keys knownKeys) {
        for (String key : new TreeSet<>(config.root().keySet())) {
            if (!knownKeys.keys.contains(key) && !key.startsWith(WRITER_KEY_PREFIX)) {
                throw new InvalidConfigurationException(messagePrefix + "unknown setting '" + pathOf(key)
                    + "'. Known settings: " + (knownKeys.keys.isEmpty() ? "none" : String.join(", ", knownKeys.keys))
                    + placeOf(config.root().get(key)));
            }
        }
        return this;
    }

    private void require(String key) {
        if (!config.hasPath(key)) {
            throw new InvalidConfigurationException(messagePrefix + "setting '" + pathOf(key) + "' is missing");
        }
    }

    /**
     * Reads a required setting through the configuration library.
     *
     * @param type the type the value must have, as the message names it, such as {@code a boolean}
     * @param getter the method of the library that reads a value of that type
     */
    private <T> T required(String key, String type, Function<String, T> getter) {
        require(key);
        try {
            return getter.apply(key);
        } catch (ConfigException.WrongType e) {
            throw invalid(key, "must be " + type + ", but was " + shown(config.getValue(key)));
        }
    }

    /**
     * Reads a size through the configuration library where it has a unit. A number of bytes is read as any
     * other integer, because the library would cut its fraction off.
     */
    private long bytes(String key) {
        String written = required(key, "a size", config::getString);
        ConfigValue value = config.getValue(key);
        if (!SIZE_WITH_UNIT.matcher(written).matches()) {
            return integer(key, "a size", "", value, Long.MIN_VALUE, Long.MAX_VALUE);
        }
        try {
            return config.getBytes(key);
        } catch (ConfigException.BadValue e) {
            throw invalid(key, "must be a size, but was " + shown(value));
        }
    }

    /**
     * Reads a duration through the configuration library, as whole nanoseconds. One that is too long for
     * a long is the greatest or the smallest value of a long.
     *
     * @throws InvalidConfigurationException if the setting is missing, no duration, a number without a unit
     *                                       other than {@code 0}, or no whole number
     */
    private long nanos(String key) {
        String written = required(key, "a duration", config::getString).strip();
        if (written.equals("0")) {
            return 0;
        }
        if (isNumber(written)) {
            throw invalid(key, "must be a duration with a unit, but was " + written);
        }
        Matcher whole = WHOLE_DURATION.matcher(written);
        boolean isWhole = whole.matches();
        // The library rejects a number that no long holds as if it were none, and cuts any other down
        String readable = isWhole
            ? new BigInteger(whole.group(1)).min(BigInteger.valueOf(Long.MAX_VALUE))
                .max(BigInteger.valueOf(Long.MIN_VALUE)) + whole.group(2)
            : written;
        long nanos;
        try {
            nanos = config.withValue(key, ConfigValueFactory.fromAnyRef(readable)).getDuration(key).toNanos();
        } catch (ConfigException.BadValue e) {
            throw invalid(key, "must be a duration, but was " + shown(config.getValue(key)));
        }
        if (!isWhole) {
            throw invalid(key, "must be a whole number with a unit, but was " + written);
        }
        return nanos;
    }

    private static boolean isNumber(String text) {
        try {
            new BigDecimal(text);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private long requiredInteger(String key, long min, long max) {
        require(key);
        return integer(key, "an integer", "", config.getValue(key), min, max);
    }

    private List<Long> requiredIntegerList(String key, long min, long max) {
        return required(key, "a list of integers", config::getList).stream()
            .map(element -> integer(key, "a list of integers", "a list with ", element, min, max))
            .toList();
    }

    /**
     * Returns the integer a value holds, for a setting that is an integer or a list of them.
     *
     * @param key the key of the setting
     * @param type the type the setting must have, as the message names it
     * @param found what the message says before the value: that it stands in a list, or nothing
     * @param value the value of the setting, or an element of its list
     * @param min the smallest integer the type of the setting holds
     * @param max the greatest integer the type of the setting holds
     */
    private long integer(String key, String type, String found, ConfigValue value, long min, long max) {
        BigDecimal integer = integerOf(value)
            .orElseThrow(() -> invalid(key, "must be " + type + ", but was " + found + shown(value)));
        if (integer.compareTo(BigDecimal.valueOf(min)) < 0 || integer.compareTo(BigDecimal.valueOf(max)) > 0) {
            throw invalid(key, "must be " + type + " between " + min + " and " + max + ", but was " + found + shown(value));
        }
        return integer.longValueExact();
    }

    /** The integer a number holds, or a string that is written as one; 2.0 is the integer 2. */
    private static Optional<BigDecimal> integerOf(ConfigValue value) {
        String text = value.valueType() == ConfigValueType.STRING ? value.unwrapped().toString().strip() : shown(value);
        try {
            return Optional.of(new BigDecimal(text)).filter(number -> number.stripTrailingZeros().scale() <= 0);
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /**
     * A value for a message: a single value as the configuration writes it, a block or a list
     * without what it holds, which may be long and may hold a password.
     */
    private static String shown(ConfigValue value) {
        return switch (value.valueType()) {
            case OBJECT -> "a block";
            case LIST -> "a list";
            // The library renders a number anew, but reads it as a string as it was written
            case NUMBER -> value.atKey("number").getString("number");
            default -> value.render(ConfigRenderOptions.concise());
        };
    }

    /**
     * The file and the line of a value for the end of a message, in brackets after a space, or
     * nothing if the value does not come from a single line of a file or of a resource of the class
     * path. A value put together from several places has a description that names them all.
     */
    private static String placeOf(ConfigValue value) {
        ConfigOrigin origin = value.origin();
        String line = ": " + origin.lineNumber();
        if (origin.resource() != null) {
            return origin.description().equals(origin.resource() + " @ " + origin.url() + line)
                ? " (" + origin.resource() + line + ")" : "";
        }
        return origin.description().equals(origin.filename() + line) ? " (" + origin.filename() + line + ")" : "";
    }

    private String pathOf(String key) {
        return pathPrefix + key;
    }

    /**
     * One entry of a block whose keys are names the user chooses: its name and the reader of its
     * settings.
     *
     * @param name the name of the entry, its key in the block
     * @param reader the reader of the entry's settings, which accepts only the keys an entry knows
     *               and names the entry's owner in its messages
     */
    public record Entry(String name, ConfigReader reader) {
    }

    /**
     * The name of a class, as a setting gives it. A name that cannot be used, because there is no
     * such class or it is of the wrong kind, is a fault of the setting and is reported as the reader
     * reports any other.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    public static final class ClassName {

        private final ConfigReader reader;
        private final String key;
        private final String name;

        private ClassName(ConfigReader reader, String key, String name) {
            this.reader = reader;
            this.key = key;
            this.name = name;
        }

        /**
         * Returns the name as the setting gives it.
         *
         * @return the fully qualified name of the class
         */
        public String name() {
            return name;
        }

        /**
         * Loads the class.
         *
         * @param <T> the type the class must implement or extend
         * @param type the type the class must implement or extend
         * @return the class
         * @throws InvalidConfigurationException if there is no such class, or it is not of the given
         *                                       type; the message names the setting and the class, and
         *                                       for a class of the wrong kind the type
         */
        public <T> Class<? extends T> load(Class<T> type) {
            Class<?> loaded;
            try {
                loaded = Class.forName(name);
            } catch (ClassNotFoundException e) {
                throw reader.invalid(key, "names '" + name + "', which is not found");
            }
            if (!type.isAssignableFrom(loaded)) {
                throw reader.invalid(key, "names '" + name + "', which does not implement " + type.getName());
            }
            return loaded.asSubclass(type);
        }
    }

    /**
     * The keys a block knows, which a reader built with them accepts and lists in the message for a
     * key it does not know.
     * <p>
     * A settings class declares one such list for its block, and one for each nested block it reads,
     * before the constants of the keys; each constant enters its key as it is defined:
     * <pre>{@code
     * private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
     * private static final String BROKER_URL = KEYS.add("broker-url");
     * }</pre>
     * so that every key is written once. The list of a class whose base class reads settings from the
     * same block begins with the keys of the base class.
     * <p>
     * <strong>Thread Safety:</strong> not thread-safe while keys are entered. A list that is filled
     * during the static initialisation of the class that declares it, and only read afterwards, may
     * be read by any thread.
     */
    public static final class Keys {

        private final SortedSet<String> keys = new TreeSet<>();

        /**
         * Creates a list without keys.
         */
        public Keys() {
        }

        /**
         * Creates a list that begins with the keys of another one, which stays as it is. A key of
         * the other list counts as entered.
         *
         * @param base the list to begin with; must not be null
         */
        public Keys(Keys base) {
            keys.addAll(base.keys);
        }

        /**
         * Enters a key the block knows.
         *
         * @param key the key; must not be null
         * @return the key, so that the constant that names it can be defined by this call
         * @throws IllegalStateException if the key was entered before; the message names the key
         */
        public String add(String key) {
            if (!keys.add(key)) {
                throw new IllegalStateException("Key '" + key + "' is entered twice");
            }
            return key;
        }
    }
}
