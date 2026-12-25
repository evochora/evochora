package org.evochora.runtime.thermodynamics.impl;

import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.spi.thermodynamics.IThermodynamicPolicy;
import org.evochora.util.ConfigReader;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigUtil;

/**
 * A universal thermodynamic policy that supports base values, read rules, and write rules.
 * <ul>
 *   <li><strong>Base values</strong>: charged for every execution, whatever it did</li>
 *   <li><strong>Read rules</strong>: charged for each molecule the instruction took out of a cell,
 *       resolved by the cell's ownership and the molecule's type and value</li>
 *   <li><strong>Write rules</strong>: charged for each molecule the instruction stored in a cell,
 *       resolved by that molecule's type and value</li>
 * </ul>
 * An instruction that both reads and writes, such as PPK, records both effects and is charged for
 * both; one that failed recorded neither and is charged its base values alone.
 * <p>
 * Configuration structure:
 * <pre>
 * base-energy = 1          # Always added
 * base-entropy = 1         # Always added
 * read-rules: {
 *   own: { ... }
 *   foreign: { ... }
 *   unowned: { ... }
 * }
 * write-rules: {
 *   ENERGY: { ... }
 *   CODE: {
 *     energy = 5, entropy = -50          # Default for all CODE values
 *     values: {
 *       "0": { energy = 1, entropy = -50 }  # Override for CODE:0 (NOP)
 *     }
 *   }
 *   DATA: { ... }
 * }
 * </pre>
 * <p>
 * The base values are required. Without {@code read-rules} or {@code write-rules} the policy has no rules
 * of that kind, and an effect no rule applies to is free. A rule states its entropy, as {@code entropy},
 * {@code entropy-permille} or both; energy it does not mention costs nothing.
 * <p>
 * Each type rule supports an optional {@code values} sub-block for value-specific overrides.
 * When a molecule is evaluated, the policy first checks for a matching value override; if none
 * is found, it falls back to the type-level default rule.
 * <p>
 * This policy runs for every executed instruction, so rule resolution is on the simulation's
 * hot path. The parsed rules are therefore compiled into arrays indexed by ownership and
 * molecule type once in the constructor; per-effect lookups are plain array
 * accesses on the packed molecule, without unpacking it into an object.
 * <p>
 * <strong>Thread Safety:</strong> immutable.
 */
public class UniversalThermodynamicPolicy implements IThermodynamicPolicy {

    private static final int DEFAULT_TYPE_KEY = -1;

    /**
     * The settings of the policy, read from the block {@code settings} of its entry.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String BASE_ENERGY = KEYS.add("base-energy");
        private static final String BASE_ENTROPY = KEYS.add("base-entropy");
        private static final String READ_RULES = KEYS.add("read-rules");
        private static final String WRITE_RULES = KEYS.add("write-rules");

        /** The energy every execution costs, whatever it did. */
        final int baseEnergy;

        /** The entropy every execution adds, whatever it did. */
        final int baseEntropy;

        /** The rules for the molecules an instruction takes out of a cell; without it they are free. */
        final Optional<ReadRules> readRules;

        /** The rules for the molecules an instruction stores in a cell; without it they are free. */
        final Optional<Map<Integer, TypeRule>> writeRules;

        /**
         * Reads the settings.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException
         *         if a setting is missing or of the wrong type, if a nested block holds a setting it does not
         *         know, if a rule states no entropy, or if a key that has to name a molecule type or a molecule
         *         value names none or means the same as another key of its block; the message names the setting
         */
        Settings(ConfigReader reader) {
            baseEnergy = reader.requiredInt(BASE_ENERGY);
            baseEntropy = reader.requiredInt(BASE_ENTROPY);
            readRules = reader.optional(READ_RULES, key -> new ReadRules(reader.block(key, ReadRules.KEYS)));
            writeRules = reader.optional(WRITE_RULES, key -> TypeRule.readAll(reader, key, key));
        }

        /** The rules for the molecules taken out of a cell, by the owner of the cell: the block {@code read-rules}. */
        static final class ReadRules {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String OWN = KEYS.add("own");
            private static final String FOREIGN = KEYS.add("foreign");
            private static final String UNOWNED = KEYS.add("unowned");

            /**
             * The rules by the molecule type for each ownership class that has some, as {@link
             * TypeRule#readAll} returns them; unmodifiable.
             */
            final Map<Ownership, Map<Integer, TypeRule>> byOwnership;

            private ReadRules(ConfigReader reader) {
                Map<Ownership, Map<Integer, TypeRule>> rules = new EnumMap<>(Ownership.class);
                read(reader, OWN).ifPresent(types -> rules.put(Ownership.OWN, types));
                read(reader, FOREIGN).ifPresent(types -> rules.put(Ownership.FOREIGN, types));
                read(reader, UNOWNED).ifPresent(types -> rules.put(Ownership.UNOWNED, types));
                byOwnership = Collections.unmodifiableMap(rules);
            }

            private static Optional<Map<Integer, TypeRule>> read(ConfigReader reader, String ownership) {
                return reader.optional(ownership,
                    key -> TypeRule.readAll(reader, key, ConfigUtil.joinPath(READ_RULES, key)));
            }
        }

        /** The rule for the molecules of one type, with the rules for single values. */
        static final class TypeRule {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(Rule.KEYS);
            private static final String VALUES = KEYS.add("values");

            /** The smallest and the greatest value a molecule holds in its bits, in two's complement. */
            private static final int MIN_VALUE = -(1 << (org.evochora.runtime.Config.VALUE_BITS - 1));
            private static final int MAX_VALUE = (1 << (org.evochora.runtime.Config.VALUE_BITS - 1)) - 1;

            /** The rule for every value that {@link #values} does not hold. */
            final Rule rule;

            /**
             * The rules for single values, by the value; without it the rule of the type holds for every value;
             * unmodifiable.
             */
            final Optional<Map<Integer, Rule>> values;

            private TypeRule(ConfigReader reader, String owner) {
                rule = new Rule(reader);
                values = reader.optional(VALUES, key -> readValues(reader, key, owner));
            }

            private static Map<Integer, Rule> readValues(ConfigReader reader, String key, String owner) {
                Map<Integer, Rule> rules = new HashMap<>();
                Map<Integer, String> names = new HashMap<>();
                for (ConfigReader.Entry entry : reader.entries(key,
                        value -> owner + "." + ConfigUtil.joinPath(key, value), Rule.KEYS)) {
                    int value = moleculeValue(entry.name()).orElseThrow(() ->
                        reader.invalid(ConfigUtil.joinPath(key, entry.name()),
                            "names no molecule value between " + MIN_VALUE + " and " + MAX_VALUE));
                    String earlier = names.putIfAbsent(value, entry.name());
                    if (earlier != null) {
                        throw reader.invalid(ConfigUtil.joinPath(key, entry.name()), "means the same as '" + earlier + "'");
                    }
                    rules.put(value, new Rule(entry.reader()));
                }
                return Collections.unmodifiableMap(rules);
            }

            /** The molecule value a name states as a decimal integer, or nothing if no molecule can hold it. */
            private static Optional<Integer> moleculeValue(String name) {
                try {
                    return Optional.of(Integer.parseInt(name)).filter(value -> value >= MIN_VALUE && value <= MAX_VALUE);
                } catch (NumberFormatException e) {
                    return Optional.empty();
                }
            }

            /**
             * Reads a block whose keys are molecule types.
             *
             * @param reader the reader of the block that holds the block of molecule types
             * @param key the key of the block of molecule types
             * @param path the path of the block of molecule types from the settings of the policy, with which
             *             the messages about an entry begin
             * @return the rules by the constant of the type, and the one for every type the block does not
             *         name under {@link #DEFAULT_TYPE_KEY}; unmodifiable
             */
            private static Map<Integer, TypeRule> readAll(ConfigReader reader, String key, String path) {
                Map<Integer, TypeRule> rules = new HashMap<>();
                Map<Integer, String> names = new HashMap<>();
                for (ConfigReader.Entry entry : reader.entries(key,
                        type -> ownerOf(path, type), KEYS)) {
                    int type = "_default".equalsIgnoreCase(entry.name()) ? DEFAULT_TYPE_KEY
                        : Molecule.getTypeConstantByName(entry.name()).orElseThrow(() ->
                            reader.invalid(ConfigUtil.joinPath(key, entry.name()), "names no molecule type"));
                    String earlier = names.putIfAbsent(type, entry.name());
                    if (earlier != null) {
                        throw reader.invalid(ConfigUtil.joinPath(key, entry.name()), "means the same as '" + earlier + "'");
                    }
                    rules.put(type, new TypeRule(entry.reader(), ownerOf(path, entry.name())));
                }
                return Collections.unmodifiableMap(rules);
            }

            private static String ownerOf(String path, String type) {
                return path + "." + ConfigUtil.joinPath(type);
            }
        }

        /**
         * What one molecule costs, for a molecule type as for a single value: fixed amounts and shares of the
         * molecule's value in thousandths, which add up. At least one of the two entropies is there.
         */
        static final class Rule {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String ENERGY = KEYS.add("energy");
            private static final String ENERGY_PERMILLE = KEYS.add("energy-permille");
            private static final String ENTROPY = KEYS.add("entropy");
            private static final String ENTROPY_PERMILLE = KEYS.add("entropy-permille");

            /** The fixed energy; without it the molecule costs no fixed energy. */
            final Optional<Integer> energy;

            /** The energy in thousandths of the value; without it the energy does not depend on the value. */
            final Optional<Integer> energyPerMille;

            /** The fixed entropy; without it the molecule adds no fixed entropy. */
            final Optional<Integer> entropy;

            /** The entropy in thousandths of the value; without it the entropy does not depend on the value. */
            final Optional<Integer> entropyPerMille;

            private Rule(ConfigReader reader) {
                energy = reader.optional(ENERGY, reader::requiredInt);
                energyPerMille = reader.optional(ENERGY_PERMILLE, reader::requiredInt);
                entropy = reader.optional(ENTROPY, reader::requiredInt);
                entropyPerMille = reader.optional(ENTROPY_PERMILLE, reader::requiredInt);
                if (entropy.isEmpty() && entropyPerMille.isEmpty()) {
                    throw reader.invalid(ENTROPY, "is missing, and so is '" + ENTROPY_PERMILLE + "'");
                }
            }
        }
    }

    /** One slot per possible value of the molecule's type field. */
    private static final int TYPE_SLOTS = 1 << org.evochora.runtime.Config.TYPE_BITS;

    /**
     * Rule for calculating energy and entropy from a molecule's value.
     * Supports both fixed values and permille-based proportional values.
     */
    private static class Rule {
        final int energyFixed;
        final int energyPerMille;
        final Integer entropyFixed;  // null if not configured
        final Integer entropyPerMille;  // null if not configured

        Rule(Settings.Rule settings) {
            // Both fixed and permille can be specified simultaneously - they will be added
            this.energyFixed = settings.energy.orElse(0);
            this.energyPerMille = settings.energyPerMille.orElse(0);
            this.entropyFixed = settings.entropy.orElse(null);
            this.entropyPerMille = settings.entropyPerMille.orElse(null);
        }

        int calculateEnergy(int value) {
            int fixed = energyFixed;
            int permille = 0;
            if (energyPerMille != 0) {
                // Use long arithmetic to prevent overflow before division
                permille = (int) (((long) Math.abs(value) * energyPerMille) / 1000L);
            }
            return fixed + permille; // Add both if both are configured
        }

        int calculateEntropy(int value) {
            int fixed = (entropyFixed != null) ? entropyFixed : 0;
            int permille = 0;
            if (entropyPerMille != null) {
                // entropyPerMille can be negative (dissipation) or positive (generation)
                permille = (int) (((long) Math.abs(value) * entropyPerMille) / 1000L);
            }
            return fixed + permille; // Add both if both are configured
        }
    }

    /**
     * Groups a default {@link Rule} with optional value-specific overrides.
     * Resolution checks for a value-specific rule first, then falls back to the type default.
     */
    private static class TypeRule {
        final Rule defaultRule;
        final Map<Integer, Rule> valueOverrides;

        TypeRule(Rule defaultRule, Map<Integer, Rule> valueOverrides) {
            this.defaultRule = defaultRule;
            this.valueOverrides = valueOverrides;
        }

        /**
         * Resolves the applicable rule for a molecule value, checking value overrides first.
         *
         * @param value The molecule's signed value.
         * @return The most specific matching rule.
         */
        Rule resolve(int value) {
            if (valueOverrides != null) {
                Rule override = valueOverrides.get(value);
                if (override != null) {
                    return override;
                }
            }
            return defaultRule;
        }
    }

    private enum Ownership { OWN, FOREIGN, UNOWNED }

    // Base values (always added)
    private final int baseEnergy;
    private final int baseEntropy;

    /**
     * Read rules compiled per ownership and molecule-type slot; the type-level default
     * rule is pre-filled into every slot without a specific rule. {@code null} when the
     * configuration has no read rules; a row is all-{@code null} when its ownership class
     * is not configured.
     */
    private final TypeRule[][] readTable;

    /** Write rules compiled per molecule-type slot, defaults pre-filled; {@code null} when absent. */
    private final TypeRule[] writeTable;

    /**
     * Creates the policy.
     *
     * @param settings the block {@code settings} of the policy's entry
     * @throws org.evochora.util.InvalidConfigurationException
     *         if a setting is missing, unknown or refused as {@link Settings} describes; the message names
     *         the setting
     */
    public UniversalThermodynamicPolicy(Config settings) {
        this(new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private UniversalThermodynamicPolicy(Settings settings) {
        this.baseEnergy = settings.baseEnergy;
        this.baseEntropy = settings.baseEntropy;

        Map<Ownership, Map<Integer, TypeRule>> readRules = new EnumMap<>(Ownership.class);
        settings.readRules.ifPresent(rules ->
            rules.byOwnership.forEach((ownership, types) -> readRules.put(ownership, typeRules(types))));
        Map<Integer, TypeRule> writeRules = settings.writeRules.map(UniversalThermodynamicPolicy::typeRules).orElse(Map.of());

        // Compile the parsed rules into per-slot tables: specific rule where configured,
        // otherwise the type-level default, so per-effect resolution is one array access.
        if (!readRules.isEmpty()) {
            this.readTable = new TypeRule[Ownership.values().length][];
            for (Map.Entry<Ownership, Map<Integer, TypeRule>> entry : readRules.entrySet()) {
                this.readTable[entry.getKey().ordinal()] = compileTypeTable(entry.getValue());
            }
            for (int i = 0; i < this.readTable.length; i++) {
                if (this.readTable[i] == null) {
                    this.readTable[i] = new TypeRule[TYPE_SLOTS];
                }
            }
        } else {
            this.readTable = null;
        }
        this.writeTable = writeRules.isEmpty() ? null : compileTypeTable(writeRules);
    }

    /** The rules the settings describe, by the same keys. */
    private static Map<Integer, TypeRule> typeRules(Map<Integer, Settings.TypeRule> types) {
        Map<Integer, TypeRule> rules = new HashMap<>();
        types.forEach((type, settings) -> rules.put(type, new TypeRule(new Rule(settings.rule),
            settings.values.map(UniversalThermodynamicPolicy::valueOverrides).orElse(null))));
        return rules;
    }

    private static Map<Integer, Rule> valueOverrides(Map<Integer, Settings.Rule> values) {
        Map<Integer, Rule> overrides = new HashMap<>();
        values.forEach((value, settings) -> overrides.put(value, new Rule(settings)));
        return overrides;
    }

    /** Expands a type-keyed rule map into one slot per possible molecule type. */
    private static TypeRule[] compileTypeTable(Map<Integer, TypeRule> typeRules) {
        TypeRule[] table = new TypeRule[TYPE_SLOTS];
        TypeRule defaultRule = typeRules.get(DEFAULT_TYPE_KEY);
        for (int slot = 0; slot < TYPE_SLOTS; slot++) {
            TypeRule specific = typeRules.get(slot << org.evochora.runtime.Config.TYPE_SHIFT);
            table[slot] = (specific != null) ? specific : defaultRule;
        }
        return table;
    }

    /** Maps a packed molecule to the table slot of its type. */
    private static int typeSlot(int moleculeInt) {
        return (moleculeInt & org.evochora.runtime.Config.TYPE_MASK) >>> org.evochora.runtime.Config.TYPE_SHIFT;
    }

    /** Classifies a cell's owner relative to the organism that acted on it. */
    private static Ownership ownershipOf(int ownerId, int actorId) {
        if (ownerId == actorId) return Ownership.OWN;
        if (ownerId == 0) return Ownership.UNOWNED;
        return Ownership.FOREIGN;
    }

    @Override
    public int baseEnergy() {
        return baseEnergy;
    }

    @Override
    public int baseEntropy() {
        return baseEntropy;
    }

    @Override
    public Thermodynamics priceEffect(boolean isWrite, int moleculeInt, int ownerId, int actorId) {
        TypeRule typeRule;
        if (isWrite) {
            if (this.writeTable == null) {
                return FREE;
            }
            typeRule = this.writeTable[typeSlot(moleculeInt)];
        } else {
            if (this.readTable == null) {
                return FREE;
            }
            typeRule = this.readTable[ownershipOf(ownerId, actorId).ordinal()][typeSlot(moleculeInt)];
        }
        if (typeRule == null) {
            return FREE;
        }
        int value = Molecule.extractSignedValue(moleculeInt);
        Rule rule = typeRule.resolve(value);
        return new Thermodynamics(rule.calculateEnergy(value), rule.calculateEntropy(value));
    }
}
