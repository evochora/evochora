package org.evochora.runtime.thermodynamics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.spi.thermodynamics.IThermodynamicPolicy;
import org.evochora.runtime.spi.thermodynamics.ThermodynamicPolicyDefinition;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigUtil;

/**
 * Manages the loading and retrieval of thermodynamic policies.
 * It assigns policies to instructions based on the configured rules (instruction overrides,
 * family overrides, default). Its configuration is read as a whole when it is created, and
 * every policy the configuration names is built then.
 * <p>
 * Optimized for performance: Uses array-based lookup by opcode ID for O(1) access.
 */
public class ThermodynamicPolicyManager {

    /** What the messages call the block the settings are read from. */
    private static final String OWNER = "thermodynamics";

    /**
     * The settings of the manager, read from the block {@code thermodynamics}. Every setting is required;
     * the blocks of the overrides may be empty.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String DEFAULT = KEYS.add("default");
        private static final String OVERRIDES = KEYS.add("overrides");

        /** The policy of every instruction no override applies to. */
        private final ThermodynamicPolicyDefinition defaultPolicy;

        /** The policies of single instructions and of families of them. */
        private final Overrides overrides;

        /**
         * Reads the settings. The policies are not built, so their own settings are not checked here.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException
         *         if a setting is missing, unknown or of the wrong type; if an override names no instruction, one
         *         that is not there, or one twice or that another override names as well; or if it names a
         *         family that is not there. The message names the setting
         */
        private Settings(ConfigReader reader) {
            String owner = ownerOf(DEFAULT);
            defaultPolicy = definition(owner,
                ConfigReader.named(owner, reader.freeBlock(DEFAULT), ThermodynamicPolicyDefinition.Settings.KEYS));
            overrides = new Overrides(reader.block(OVERRIDES, Overrides.KEYS));
        }

        /** What the messages call the policy whose entry stands at a place below {@code thermodynamics}. */
        private static String ownerOf(String... path) {
            return OWNER + "." + ConfigUtil.joinPath(path);
        }

        private static ThermodynamicPolicyDefinition definition(String owner, ConfigReader entry) {
            return new ThermodynamicPolicyDefinition(owner, new ThermodynamicPolicyDefinition.Settings(entry));
        }

        /** The policies of single instructions and of families of them: the block {@code overrides}. */
        private static final class Overrides {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
            private static final String INSTRUCTIONS = KEYS.add("instructions");
            private static final String FAMILIES = KEYS.add("families");

            /** The policies of single instructions; no instruction stands in two of them; unmodifiable. */
            private final List<InstructionOverride> instructions;

            /** The policies by the class of the instructions they apply to; unmodifiable. */
            private final Map<Class<? extends Instruction>, ThermodynamicPolicyDefinition> families;

            private Overrides(ConfigReader reader) {
                instructions = readInstructions(reader);
                families = readFamilies(reader);
            }

            private static List<InstructionOverride> readInstructions(ConfigReader reader) {
                Set<String> known = Instruction.getInstructionSetInfo().stream()
                    .map(Instruction.InstructionInfo::name).collect(Collectors.toSet());
                List<InstructionOverride> overrides = new ArrayList<>();
                Map<String, String> entryByInstruction = new HashMap<>();
                for (ConfigReader.Entry entry : reader.entries(INSTRUCTIONS,
                        name -> ownerOf(OVERRIDES, INSTRUCTIONS, name), InstructionOverride.KEYS)) {
                    InstructionOverride override = new InstructionOverride(entry.reader(),
                        ownerOf(OVERRIDES, INSTRUCTIONS, entry.name()), known);
                    for (String instruction : override.instructions) {
                        String earlier = entryByInstruction.putIfAbsent(instruction, entry.name());
                        if (earlier != null) {
                            throw entry.reader().invalid(InstructionOverride.INSTRUCTIONS,
                                "names '" + instruction + "', which the entry '" + earlier + "' names as well");
                        }
                    }
                    overrides.add(override);
                }
                return List.copyOf(overrides);
            }

            private static Map<Class<? extends Instruction>, ThermodynamicPolicyDefinition> readFamilies(ConfigReader reader) {
                Map<Class<? extends Instruction>, ThermodynamicPolicyDefinition> policies = new LinkedHashMap<>();
                for (ConfigReader.Entry entry : reader.entries(FAMILIES,
                        name -> ownerOf(OVERRIDES, FAMILIES, name), ThermodynamicPolicyDefinition.Settings.KEYS)) {
                    policies.put(readFamily(reader, entry.name()),
                        definition(ownerOf(OVERRIDES, FAMILIES, entry.name()), entry.reader()));
                }
                return Collections.unmodifiableMap(policies);
            }

            private static Class<? extends Instruction> readFamily(ConfigReader reader, String className) {
                Class<?> family;
                try {
                    family = Class.forName(className);
                } catch (ClassNotFoundException e) {
                    throw reader.invalid(ConfigUtil.joinPath(FAMILIES, className), "names a class that is not found");
                }
                if (!Instruction.class.isAssignableFrom(family)) {
                    throw reader.invalid(ConfigUtil.joinPath(FAMILIES, className), "names a class that is no instruction");
                }
                return family.asSubclass(Instruction.class);
            }
        }

        /** The policy of some instructions: an entry of the block {@code instructions}. */
        private static final class InstructionOverride {

            private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(ThermodynamicPolicyDefinition.Settings.KEYS);
            private static final String INSTRUCTIONS = KEYS.add("instructions");

            /** The names of the instructions, in upper case, at least one; unmodifiable. */
            private final Set<String> instructions;

            /** The policy of these instructions. */
            private final ThermodynamicPolicyDefinition policy;

            private InstructionOverride(ConfigReader reader, String owner, Set<String> known) {
                Set<String> names = new TreeSet<>();
                for (String configured : reader.requiredStringList(INSTRUCTIONS)) {
                    String name = configured.toUpperCase(Locale.ROOT);
                    if (!known.contains(name)) {
                        throw reader.invalid(INSTRUCTIONS, "names '" + configured + "', which is no instruction");
                    }
                    if (!names.add(name)) {
                        throw reader.invalid(INSTRUCTIONS, "names '" + name + "' twice");
                    }
                }
                if (names.isEmpty()) {
                    throw reader.invalid(INSTRUCTIONS, "must name at least one instruction, but was []");
                }
                instructions = Collections.unmodifiableSet(names);
                policy = definition(owner, reader);
            }
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(ThermodynamicPolicyManager.class);

    private final IThermodynamicPolicy defaultPolicy;
    private final Map<String, IThermodynamicPolicy> instructionPolicies = new HashMap<>();
    private final Map<Class<? extends Instruction>, IThermodynamicPolicy> familyPolicies = new HashMap<>();

    /**
     * Policy per opcode id, sized once for the whole instruction set.
     * <p>
     * Instructions execute concurrently in the first wave of a tick, so this array is written from
     * several threads. Three properties make that safe without synchronisation, and all three are
     * needed:
     * <ul>
     *   <li>The field is final, so the array reference is visible to every thread once the
     *       constructor completes. An array that grew on demand would lose this: replacing the
     *       reference is not idempotent, and a thread could index the shorter array it had read
     *       before another thread enlarged it.</li>
     *   <li>A slot only ever receives a policy that {@link #resolvePolicy} took from a final field
     *       of this class — the two override maps or the default. Nothing is constructed on the
     *       lookup path, so two threads filling the same slot write the same reference.</li>
     *   <li>The manager itself is held in a final field by its owner, so the policies it hands out
     *       are fully constructed for every thread that reaches them. Publishing a manager unsafely
     *       would break that, whatever this field does.</li>
     * </ul>
     * <p>
     * The array covers every opcode there is: the instruction set is registered in one go, and asking
     * for it is what registers it.
     */
    private final IThermodynamicPolicy[] policyByOpcodeId;

    /**
     * Creates the manager and every policy its configuration names.
     * <p>
     * The policy array is sized to cover every registered opcode; asking for them registers the
     * instruction set if that has not happened yet.
     *
     * @param config The "thermodynamics" configuration block.
     * @throws org.evochora.util.InvalidConfigurationException
     *         if the block or the settings of a policy cannot be used: a setting is missing, unknown or of the
     *         wrong type, an override names an instruction or a family that is not there, or an instruction
     *         that stands there already, or a policy rejects a value; the message names the setting
     * @throws IllegalStateException if a configured class cannot be constructed as a policy
     */
    public ThermodynamicPolicyManager(Config config) {
        this(new Settings(ConfigReader.named(OWNER, config, Settings.KEYS)));
    }

    private ThermodynamicPolicyManager(Settings settings) {
        this.defaultPolicy = settings.defaultPolicy.build();
        LOG.debug("Loaded default thermodynamic policy: {}", defaultPolicy.getClass().getSimpleName());

        settings.overrides.instructions.forEach(override -> {
            IThermodynamicPolicy policy = override.policy.build();
            for (String name : override.instructions) {
                instructionPolicies.put(name, policy);
                LOG.debug("Registered policy {} for instruction {}", policy.getClass().getSimpleName(), name);
            }
        });
        settings.overrides.families.forEach((family, definition) -> {
            IThermodynamicPolicy policy = definition.build();
            familyPolicies.put(family, policy);
            LOG.debug("Registered policy {} for family {}", policy.getClass().getSimpleName(), family.getName());
        });
        this.policyByOpcodeId = new IThermodynamicPolicy[highestOpcodeId() + 1];
    }

    /**
     * The largest opcode id any instruction can carry into {@link #getPolicy}.
     * <p>
     * Taken from the registered instruction set rather than from a fixed bound, so the array matches
     * what actually exists.
     */
    private static int highestOpcodeId() {
        // Asking registers the instruction set if that has not happened yet, so the answer describes
        // every instruction there is.
        List<Instruction.InstructionInfo> registered = Instruction.getInstructionSetInfo();
        int highest = 0;
        for (Instruction.InstructionInfo info : registered) {
            highest = Math.max(highest, info.opcodeId());
        }
        return highest;
    }

    /**
     * Retrieves the thermodynamic policy for the given instruction.
     * <p>
     * Optimized for performance: Uses array-based lookup by opcode ID first,
     * falling back to name/family lookup only if not cached.
     * <p>
     * Resolution order:
     * 1. Array lookup by opcode ID (fast path, O(1))
     * 2. Specific instruction name override.
     * 3. Instruction family override.
     * 4. Default policy.
     *
     * @param instruction The instruction to get the policy for.
     * @return The assigned IThermodynamicPolicy.
     */
    public IThermodynamicPolicy getPolicy(Instruction instruction) {
        // Extract opcode value from fullOpcodeId (remove TYPE_CODE bits)
        int opcodeId = instruction.getFullOpcodeId() & org.evochora.runtime.Config.VALUE_MASK;

        // The array covers every registered opcode. An unknown opcode - a CODE molecule whose value
        // names no instruction, which a mutation or a POKE can write anywhere - reaches this method
        // too: the virtual machine plans it as a NOP that keeps the unknown id, so that the record
        // of the failed instruction shows what was executed. Such an id is resolved by the
        // instruction's class like any other and, lying outside the array, is not cached.
        if (opcodeId >= policyByOpcodeId.length) {
            return resolvePolicy(instruction);
        }
        IThermodynamicPolicy cached = policyByOpcodeId[opcodeId];
        if (cached != null) {
            return cached;
        }

        IThermodynamicPolicy policy = resolvePolicy(instruction);
        policyByOpcodeId[opcodeId] = policy;

        return policy;
    }

    private IThermodynamicPolicy resolvePolicy(Instruction instruction) {
        // 1. Check for instruction-specific policy
        IThermodynamicPolicy policy = instructionPolicies.get(instruction.getName());
        if (policy != null) {
            return policy;
        }

        // 2. Check for family-specific policy
        // We walk up the class hierarchy to find the most specific registered family
        Class<?> clazz = instruction.getClass();
        while (clazz != null && Instruction.class.isAssignableFrom(clazz)) {
            @SuppressWarnings("unchecked")
            Class<? extends Instruction> instructionClass = (Class<? extends Instruction>) clazz;
            policy = familyPolicies.get(instructionClass);
            if (policy != null) {
                return policy;
            }
            clazz = clazz.getSuperclass();
        }

        // 3. Fallback to default policy
        return defaultPolicy;
    }
}
