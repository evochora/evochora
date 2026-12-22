package org.evochora.util;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Function;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigObject;
import com.typesafe.config.ConfigValue;
import com.typesafe.config.ConfigValueType;

/**
 * Reads the settings of a component from its configuration, for the class that holds a
 * component's settings as fields and is built once at startup.
 * <p>
 * A setting has its default in {@code reference.conf} and none in the code, so a setting that is
 * missing is an error of the configuration. Every {@code required} method here fails for a missing
 * setting with a message that names the component and the setting, where the configuration library
 * alone would name only the setting.
 * <p>
 * A setting is optional only where its absence has a meaning of its own, as a card without an
 * upper bound of its points has. A value that would otherwise stand in the code is no reason: it
 * stands in {@code reference.conf}, and the setting is required. An optional setting is read
 * through an {@code optional} method, which returns an empty value for a missing setting and checks
 * a present one like the required method of its type.
 * <p>
 * A reader built with the keys its block knows rejects every other key of the block at once, with
 * a message that names the key, where it was set and the keys the block knows. The check holds for
 * the keys directly in the block. A settings class builds its reader this way and reads a nested
 * block through {@link #block(String, Keys)}, which checks the keys of that block in the same way;
 * its keys are then single keys. A nested block whose keys are names the user chooses and whose
 * values are entries of one form is read through {@link #entries(String, Function, Keys)}, which
 * gives a reader for each entry that checks its keys in the same way, or through
 * {@link #entry(String, String, String, Keys)} for the one entry of a given name. Any other nested block whose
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

    private final String owner;
    private final String pathPrefix;
    private final Config config;

    /**
     * Creates a reader for the settings of one component that checks no keys: the block may hold
     * keys the component does not read. Meant for a component that is no settings class.
     *
     * @param owner the component the settings belong to, as the messages name it, for example
     *              {@code Embedded broker (server-id=1)}; must not be null
     * @param config the configuration the settings are read from; must not be null
     */
    public ConfigReader(String owner, Config config) {
        this(owner, "", config);
    }

    /**
     * Creates a reader for the settings of one component that accepts only the keys the
     * component knows.
     *
     * @param owner the component the settings belong to, as the messages name it, for example
     *              {@code Embedded broker (server-id=1)}; must not be null
     * @param config the configuration the settings are read from; must not be null
     * @param knownKeys the keys the block may hold directly; must not be null
     * @throws IllegalArgumentException if the block holds a key that is not one of
     *                                  {@code knownKeys} and does not begin with {@code x-}, a key
     *                                  whose value is {@code null} included; the message names the component, the first such
     *                                  key in sorted order, where it was set and the known keys
     */
    public ConfigReader(String owner, Config config, Keys knownKeys) {
        this(owner, "", config);
        checkKeys(knownKeys);
    }

    private ConfigReader(String owner, String pathPrefix, Config config) {
        this.owner = owner;
        this.pathPrefix = pathPrefix;
        this.config = config;
    }

    /**
     * Returns a reader for the nested block under a key, which accepts only the keys that block
     * knows. Its messages name the component of this reader and a setting by its full path from
     * this reader's block, such as {@code journal-retention.enabled}.
     *
     * @param key the key of the nested block
     * @param knownKeys the keys the nested block may hold directly; must not be null
     * @return the reader of the nested block
     * @throws IllegalArgumentException if the block is missing or {@code null}, or if it holds a
     *                                  key that is not one of {@code knownKeys} and does not begin
     *                                  with {@code x-}; the message names
     *                                  the component and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value under the key is not a
     *                                                       block
     */
    public ConfigReader block(String key, Keys knownKeys) {
        require(key);
        ConfigReader nested = new ConfigReader(owner, pathOf(key) + ".", config.getConfig(key));
        nested.checkKeys(knownKeys);
        return nested;
    }

    /**
     * Reads a required boolean setting.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing; the message names the component
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a boolean
     */
    public boolean requiredBoolean(String key) {
        require(key);
        return config.getBoolean(key);
    }

    /**
     * Reads a required int setting.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing; the message names the component
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not an int
     */
    public int requiredInt(String key) {
        require(key);
        return config.getInt(key);
    }

    /**
     * Reads a required int setting that has a lower bound.
     *
     * @param key the key of the setting
     * @param min the smallest value the setting may have
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing or smaller than {@code min}; the
     *                                  message names the component, the setting and, for a value
     *                                  that is too small, the bound and the value
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not an int
     */
    public int requiredInt(String key, int min) {
        int value = requiredInt(key);
        if (value < min) {
            throw new IllegalArgumentException(
                owner + ": setting '" + pathOf(key) + "' must be at least " + min + ", but was " + value);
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
     * @throws IllegalArgumentException if the setting is missing, smaller than {@code min} or greater
     *                                  than {@code max}; the message names the component, the setting
     *                                  and, for a value out of bounds, the bound and the value
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not an int
     */
    public int requiredInt(String key, int min, int max) {
        int value = requiredInt(key, min);
        if (value > max) {
            throw new IllegalArgumentException(
                owner + ": setting '" + pathOf(key) + "' must be at most " + max + ", but was " + value);
        }
        return value;
    }

    /**
     * Reads a required long setting.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing; the message names the component
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a long
     */
    public long requiredLong(String key) {
        require(key);
        return config.getLong(key);
    }

    /**
     * Reads a required long setting that has a lower bound.
     *
     * @param key the key of the setting
     * @param min the smallest value the setting may have
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing or smaller than {@code min}; the
     *                                  message names the component, the setting and, for a value
     *                                  that is too small, the bound and the value
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a long
     */
    public long requiredLong(String key, long min) {
        long value = requiredLong(key);
        if (value < min) {
            throw new IllegalArgumentException(
                owner + ": setting '" + pathOf(key) + "' must be at least " + min + ", but was " + value);
        }
        return value;
    }

    /**
     * Reads a required double setting.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing; the message names the component
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a number
     */
    public double requiredDouble(String key) {
        require(key);
        return config.getDouble(key);
    }

    /**
     * Reads a required double setting that has a lower bound, which is a whole number.
     *
     * @param key the key of the setting
     * @param min the smallest value the setting may have
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing or smaller than {@code min}; the
     *                                  message names the component, the setting and, for a value
     *                                  that is too small, the bound and the value
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a number
     */
    public double requiredDouble(String key, int min) {
        double value = requiredDouble(key);
        if (value < min) {
            throw new IllegalArgumentException(
                owner + ": setting '" + pathOf(key) + "' must be at least " + min + ", but was " + value);
        }
        return value;
    }

    /**
     * Reads a required string setting.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing; the message names the component
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a string
     */
    public String requiredString(String key) {
        require(key);
        return config.getString(key);
    }

    /**
     * Reads a required list of strings. An empty list is a value like any other.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing; the message names the component
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a list of strings
     */
    public List<String> requiredStringList(String key) {
        require(key);
        return config.getStringList(key);
    }

    /**
     * Reads a required list of ints. An empty list is a value like any other.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing; the message names the component
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a list of ints
     */
    public List<Integer> requiredIntList(String key) {
        require(key);
        return config.getIntList(key);
    }

    /**
     * Reads a required list of longs. An empty list is a value like any other.
     *
     * @param key the key of the setting
     * @return the value of the setting
     * @throws IllegalArgumentException if the setting is missing; the message names the component
     *                                  and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a list of longs
     */
    public List<Long> requiredLongList(String key) {
        require(key);
        return config.getLongList(key);
    }

    /**
     * Returns the block under a key as it stands, for a block whose keys are names the user
     * chooses, such as the names of the services of a pipeline, and for a block whose keys another
     * class checks, the one that receives the block. The reader does not look into the block: its
     * keys are not checked here, and what it holds is read by whoever receives it.
     *
     * @param key the key of the block
     * @return the block; it may be empty
     * @throws IllegalArgumentException if the block is missing or {@code null}; the message names
     *                                  the component and the setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value under the key is not a
     *                                                       block
     */
    public Config freeBlock(String key) {
        require(key);
        return config.getConfig(key);
    }

    /**
     * Reads an optional int setting, for a setting whose absence has a meaning of its own.
     *
     * @param key the key of the setting
     * @return the value of the setting, or an empty value if the setting is missing
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not an int
     */
    public OptionalInt optionalInt(String key) {
        return config.hasPath(key) ? OptionalInt.of(config.getInt(key)) : OptionalInt.empty();
    }

    /**
     * Reads an optional list of strings, for a setting whose absence has a meaning of its own. An
     * empty list is a value like any other.
     *
     * @param key the key of the setting
     * @return the value of the setting, or an empty value if the setting is missing
     * @throws com.typesafe.config.ConfigException.WrongType if the value is not a list of strings
     */
    public Optional<List<String>> optionalStringList(String key) {
        return config.hasPath(key) ? Optional.of(config.getStringList(key)) : Optional.empty();
    }

    /**
     * Returns an optional block under a key as it stands, for a block whose absence has a meaning
     * of its own. Like {@link #freeBlock(String)}, the reader does not look into the block: its
     * keys are not checked here, and what it holds is read by whoever receives it.
     *
     * @param key the key of the block
     * @return the block, which may be empty, or an empty value if the block is missing
     * @throws com.typesafe.config.ConfigException.WrongType if the value under the key is not a
     *                                                       block
     */
    public Optional<Config> optionalFreeBlock(String key) {
        return config.hasPath(key) ? Optional.of(config.getConfig(key)) : Optional.empty();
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
     * @throws IllegalArgumentException if the block is missing or {@code null}, if an entry is no
     *                                  block, or if an entry holds a key that is not one of
     *                                  {@code knownKeys} and does not begin with {@code x-}; the
     *                                  message names the component or the entry's owner, and the
     *                                  setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value under the key is not a
     *                                                       block
     */
    public List<Entry> entries(String key, Function<String, String> ownerOfEntry, Keys knownKeys) {
        require(key);
        ConfigObject block = config.getObject(key);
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
     *                     {@code owner + ", resource '" + name + "'"}
     * @param knownKeys the keys the entry may hold directly; must not be null
     * @return the reader of the entry, or an empty value if the block has no entry of that name or
     *         the entry is {@code null}
     * @throws IllegalArgumentException if the block is missing or {@code null}, if the entry is no
     *                                  block, or if it holds a key that is not one of
     *                                  {@code knownKeys} and does not begin with {@code x-}; the
     *                                  message names the component or the entry's owner, and the
     *                                  setting
     * @throws com.typesafe.config.ConfigException.WrongType if the value under the key is not a
     *                                                       block
     */
    public Optional<ConfigReader> entry(String key, String name, String ownerOfEntry, Keys knownKeys) {
        require(key);
        ConfigValue value = config.getObject(key).get(name);
        if (value == null || value.valueType() == ConfigValueType.NULL) {
            return Optional.empty();
        }
        return Optional.of(entryReader(value, ownerOfEntry, knownKeys));
    }

    /**
     * Returns the reader of an entry of a block of entries, which accepts only the keys an entry
     * knows.
     *
     * @throws IllegalArgumentException if the entry is no block, or it holds a key it does not know
     */
    private static ConfigReader entryReader(ConfigValue value, String ownerOfEntry, Keys knownKeys) {
        if (!(value instanceof ConfigObject entry)) {
            throw new IllegalArgumentException(ownerOfEntry + ": the entry is no block but "
                + value.valueType().name().toLowerCase(Locale.ROOT) + " (" + value.origin().description() + ")");
        }
        ConfigReader reader = new ConfigReader(ownerOfEntry, "", entry.toConfig());
        reader.checkKeys(knownKeys);
        return reader;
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
     * @throws IllegalArgumentException if the value under the key is not a block; the message names
     *                                  the component and the setting
     */
    public Optional<List<String>> optionalEntryNames(String key) {
        if (!config.hasPath(key)) {
            return Optional.empty();
        }
        ConfigValue value = config.getValue(key);
        if (!(value instanceof ConfigObject block)) {
            throw new IllegalArgumentException(owner + ": setting '" + pathOf(key)
                + "' must be a block of named entries, but is " + value.valueType().name().toLowerCase(Locale.ROOT));
        }
        return Optional.of(new TreeSet<>(block.keySet()).stream()
            .filter(name -> block.get(name).valueType() != ConfigValueType.NULL)
            .toList());
    }

    /**
     * Reads an optional setting of any type, for a setting whose absence has a meaning of its own
     * and whose value may be a text, a number, a boolean, a list or a block. The value is returned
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
     * @return the exception; its message names the component and the setting, followed by
     *         {@code fault}
     */
    public IllegalArgumentException invalid(String key, String fault) {
        return new IllegalArgumentException(owner + ": setting '" + pathOf(key) + "' " + fault);
    }

    private void checkKeys(Keys knownKeys) {
        for (String key : new TreeSet<>(config.root().keySet())) {
            if (!knownKeys.keys.contains(key) && !key.startsWith(WRITER_KEY_PREFIX)) {
                throw new IllegalArgumentException(owner + ": unknown setting '" + pathOf(key) + "' ("
                    + config.root().get(key).origin().description() + "). Known settings: "
                    + String.join(", ", knownKeys.keys));
            }
        }
    }

    private void require(String key) {
        if (!config.hasPath(key)) {
            throw new IllegalArgumentException(owner + ": setting '" + pathOf(key) + "' is missing");
        }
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
