package org.evochora.runtime;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.evochora.compiler.Compiler;
import org.evochora.compiler.api.CompilationException;
import org.evochora.compiler.api.ProgramArtifact;
import org.evochora.runtime.internal.services.SeededRandomProvider;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.label.HammingLabelMatchingStrategy;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.EnvironmentProperties;
import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.spi.ILabelMatchingStrategy;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.runtime.thermodynamics.ThermodynamicPolicyManager;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * JMH benchmark for {@link Simulation#tick()}.
 * <p>
 * Measures simulation throughput (ticks per second) across different
 * parallelism levels and assembly programs. Each iteration starts with
 * a fresh simulation containing a configurable number of organisms, each
 * running the selected program.
 * <p>
 * Run with: {@code ./gradlew jmh}
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(2)
@Warmup(iterations = 2, time = 3)
@Measurement(iterations = 5, time = 3)
public class SimulationBenchmark {

    private static final int ENV_SIZE = 1024;
    private static final int MAX_ENERGY = 32767;

    /**
     * Thermodynamic configuration with zero costs to prevent organism death
     * during measurement. Isolates pure instruction-execution throughput from
     * energy/entropy bookkeeping.
     */
    private static final String THERMODYNAMIC_CONFIG = """
            default {
              class-name = "org.evochora.runtime.thermodynamics.impl.UniversalThermodynamicPolicy"
              settings {
                base-energy = 0
                base-entropy = 0
              }
            }
            overrides {
              instructions {
                cell-access {
                  instructions = [PEEK, PEKI, PEKS, POKE, POKI, POKS, PPKR, PPKI, PPKS]
                  class-name = "org.evochora.runtime.thermodynamics.impl.UniversalThermodynamicPolicy"
                  settings {
                    base-energy = 0
                    base-entropy = 0
                    read-rules {
                      own:       { _default: { energy = 0, entropy = 0 }, ENERGY: { energy = 0, entropy = 0 }, STRUCTURE: { energy = 0, entropy = 0 }, CODE: { energy = 0, entropy = 0 }, DATA: { energy = 0, entropy = 0 } }
                      foreign:   { _default: { energy = 0, entropy = 0 }, ENERGY: { energy = 0, entropy = 0 }, STRUCTURE: { energy = 0, entropy = 0 }, CODE: { energy = 0, entropy = 0 }, DATA: { energy = 0, entropy = 0 } }
                      unowned:   { _default: { energy = 0, entropy = 0 }, ENERGY: { energy = 0, entropy = 0 }, STRUCTURE: { energy = 0, entropy = 0 }, CODE: { energy = 0, entropy = 0 }, DATA: { energy = 0, entropy = 0 } }
                    }
                    write-rules {
                      ENERGY    { energy = 0, entropy = 0 }
                      STRUCTURE { energy = 0, entropy = 0 }
                      CODE      { energy = 0, entropy = 0 }
                      DATA      { energy = 0, entropy = 0 }
                    }
                  }
                }
              }
              families {}
            }
            """;

    /**
     * The programs of the tick benchmark. {@code ARITHMETIC}, {@code BITWISE} and {@code VECTOR}
     * each execute every instruction of one family in each of its operand forms, register,
     * immediate and stack, with the data stack empty again at the end of the loop; the others
     * exercise one path of the machine. The default parameter set runs {@code REALISTIC} and
     * {@code PROC_CALL}; a family program is selected with {@code -p assembly=<NAME>}.
     */
    private static final Map<String, String> PROGRAMS = Map.of(
            "ARITHMETIC", """
                    START:
                      SETI %DR0 DATA:7
                      SETI %DR1 DATA:3
                      ADDR %DR0 %DR1
                      ADDI %DR0 DATA:1
                      SUBR %DR0 %DR1
                      SUBI %DR0 DATA:1
                      MULR %DR0 %DR1
                      MULI %DR0 DATA:2
                      DIVR %DR0 %DR1
                      DIVI %DR0 DATA:2
                      MODR %DR0 %DR1
                      MODI %DR0 DATA:5
                      NEGR %DR0
                      ABSR %DR0
                      INCR %DR0
                      DECR %DR0
                      MINR %DR0 %DR1
                      MINI %DR0 DATA:4
                      MAXR %DR0 %DR1
                      MAXI %DR0 DATA:2
                      SGNR %DR0
                      SETV %DR2 1|2
                      SETV %DR3 3|-1
                      ADDR %DR2 %DR3
                      SUBR %DR2 %DR3
                      DOTR %DR4 %DR2 %DR3
                      CRSR %DR4 %DR2 %DR3
                      PUSI DATA:7
                      PUSI DATA:3
                      ADDS
                      PUSI DATA:3
                      SUBS
                      PUSI DATA:3
                      MULS
                      PUSI DATA:4
                      SWAP
                      DIVS
                      PUSI DATA:3
                      SWAP
                      MODS
                      NEGS
                      ABSS
                      INCS
                      DECS
                      PUSI DATA:5
                      MINS
                      PUSI DATA:5
                      MAXS
                      SGNS
                      DROP
                      PUSV 1|2
                      PUSV 3|-1
                      DOTS
                      DROP
                      PUSV 1|2
                      PUSV 3|-1
                      CRSS
                      DROP
                      PUSV 1|2
                      PUSV 3|-1
                      ADDS
                      PUSV 3|-1
                      SUBS
                      DROP
                      JMPI START
                    """,
            "BITWISE", """
                    START:
                      SETI %DR0 DATA:0b1011
                      SETI %DR1 DATA:0b0110
                      ANDR %DR0 %DR1
                      ANDI %DR0 DATA:0b1111
                      ORR %DR0 %DR1
                      ORI %DR0 DATA:0b1000
                      XORR %DR0 %DR1
                      XORI %DR0 DATA:0b0001
                      NADR %DR0 %DR1
                      NADI %DR0 DATA:0b0101
                      NORR %DR0 %DR1
                      NORI %DR0 DATA:0b0011
                      EQUR %DR0 %DR1
                      EQUI %DR0 DATA:0b1100
                      ADNR %DR0 %DR1
                      ADNI %DR0 DATA:0b0010
                      ORNR %DR0 %DR1
                      ORNI %DR0 DATA:0b0100
                      NOT %DR0
                      SETI %DR2 DATA:3
                      SHLR %DR0 %DR2
                      SHLI %DR0 DATA:2
                      SHRR %DR0 %DR2
                      SHRI %DR0 DATA:1
                      ROTR %DR0 %DR2
                      ROTI %DR0 DATA:5
                      PCNR %DR3 %DR0
                      SETI %DR4 DATA:0b1011
                      SETI %DR5 DATA:1
                      BSNR %DR3 %DR4 %DR5
                      BSNI %DR3 %DR4 DATA:2
                      PUSI DATA:0b1011
                      PUSI DATA:0b0110
                      ANDS
                      PUSI DATA:0b0110
                      ORS
                      PUSI DATA:0b0110
                      XORS
                      PUSI DATA:0b0110
                      NADS
                      PUSI DATA:0b0110
                      NORS
                      PUSI DATA:0b0110
                      EQUS
                      PUSI DATA:0b0110
                      ADNS
                      PUSI DATA:0b0110
                      ORNS
                      NOTS
                      PUSI DATA:3
                      SWAP
                      SHLS
                      PUSI DATA:3
                      SWAP
                      SHRS
                      PUSI DATA:5
                      ROTS
                      PCNS
                      DROP
                      PUSI DATA:0b1011
                      PUSI DATA:2
                      BSNS
                      DROP
                      JMPI START
                    """,
            "VECTOR", """
                    START:
                      SETV %DR0 1|2
                      SETI %DR1 DATA:0
                      SETI %DR2 DATA:9
                      VGTR %DR3 %DR0 %DR1
                      VGTI %DR3 %DR0 DATA:1
                      VSTR %DR0 %DR1 %DR2
                      VSTI %DR0 DATA:1 DATA:5
                      PUSI DATA:4
                      PUSI DATA:6
                      VBLD %DR4
                      SETI %DR5 DATA:0b0001
                      B2VR %DR6 %DR5
                      B2VI %DR6 DATA:0b0010
                      V2BR %DR7 %DR6
                      V2BI %DR7 1|0
                      SETI %DR1 DATA:0
                      SETI %DR2 DATA:1
                      RTRR %DR0 %DR1 %DR2
                      RTRI %DR0 DATA:0 DATA:1
                      PUSV 1|2
                      PUSI DATA:0
                      VGTS
                      DROP
                      PUSV 1|2
                      PUSI DATA:0
                      PUSI DATA:9
                      VSTS
                      DROP
                      PUSI DATA:4
                      PUSI DATA:6
                      VBLS
                      DROP
                      PUSI DATA:0b0001
                      B2VS
                      V2BS
                      DROP
                      PUSV 1|2
                      PUSI DATA:0
                      PUSI DATA:1
                      RTRS
                      DROP
                      JMPI START
                    """,
            "ENVIRONMENT", """
                    START:
                      SETI %DR0 DATA:5
                      POKI %DR0 0|1
                      PEKI %DR1 0|1
                      JMPI START
                    """,
            "REALISTIC", """
                    MAIN:
                      SETI %DR2 DATA:0
                      IFI %DR2 DATA:0
                      SCNI %DR4 0|1
                      INI %DR2 DATA:99
                      NRG %DR1
                      GTI %DR1 DATA:0
                      JMPI SEC_B
                    SEC_B:
                      LTI %DR2 DATA:50
                      ADDI %DR0 DATA:1
                      GETI %DR1 DATA:0
                      SETI %DR5 DATA:42
                      LETI %DR2 DATA:50
                      JMPI SEC_C
                    SEC_C:
                      IFTI %DR2 DATA:0
                      NTR %DR6
                      IFI %DR2 DATA:0
                      PPKI %DR5 0|1
                      INI %DR2 DATA:1
                      JMPI SEC_D
                    SEC_D:
                      GTI %DR1 DATA:0
                      ADDI %DR0 DATA:1
                      LTI %DR2 DATA:100
                      SCNI %DR4 0|-1
                      JMPI MAIN
                    """,
            "LOCATION", """
                    MAIN:
                      DPLR %LR0
                      PUSL %LR0
                      POPL %LR1
                      LRLR %LR2 %LR0
                      SKLR %LR0
                      LRDR %DR0 %LR0
                      CRLR %LR2
                      JMPI MAIN
                    """,
            "NEIGHBOURS", """
                    START:
                      SEKI 0|1
                      SEKI 0|-1
                      SPNR %DR0
                      SNTI %DR1 ENERGY:0
                      SCNI %DR2 0|1
                      IFPI 0|1
                      IFVI 0|1
                      IFMI 1|0
                      INFI 1|0
                      JMPI START
                    """,
            "SKIP", """
                    START:
                      SETI %DR0 DATA:1
                      IFI %DR0 DATA:0
                      ADDI %DR1 DATA:1
                      INI %DR0 DATA:1
                      ADDI %DR1 DATA:1
                      GTI %DR0 DATA:5
                      ADDI %DR1 DATA:1
                      LTI %DR0 DATA:0
                      ADDI %DR1 DATA:1
                      JMPI START
                    """,
            "PROC_CALL", """
                    .PROC WORK REF rA VAL vB
                      ADDI rA DATA:1
                      ADDI vB DATA:1
                      RET
                    .ENDPROC

                    MAIN:
                      SETI %DR0 DATA:0
                      CALL WORK REF %DR0 VAL DATA:42
                      CALL WORK REF %DR0 VAL DATA:42
                      CALL WORK REF %DR0 VAL DATA:42
                      JMPI MAIN
                    """
    );

    /** Assembly program to execute. */
    @Param({/* "ARITHMETIC", "BITWISE", "VECTOR", "ENVIRONMENT", "LOCATION", "NEIGHBOURS", "SKIP", */ "REALISTIC", "PROC_CALL"})
    private String assembly;

    /** Number of organisms in the simulation. */
    @Param({"100", "500", "2000"})
    private int organisms;

    /** Parallelism level for the simulation's Plan and Execute phases. */
    @Param({"4"})
    private int parallelism;

    /**
     * Selection spread of the label-matching strategy. {@code 0} takes the nearest of several own
     * labels on the best Hamming stage; a positive value draws one of them by lottery, which
     * exercises the organism's random source on the control-flow path. A jump with a single own
     * candidate draws nothing either way.
     */
    @Param({"0"})
    private int selectionSpread;

    /**
     * Share of the organisms, in percent, that are placed without their LABEL molecules. Their
     * label references have no own match, so every jump and call of theirs runs the foreign search
     * and resolves to the homologous label of a neighbour — the case that is common once parasites
     * exist. They are spread evenly among the others, as parasites live among their hosts. All
     * organisms carry the same label values, so one value's list is as long as the population.
     */
    @Param({"0"})
    private int orphanedPercent;

    private Map<String, ProgramArtifact> compiledPrograms;
    private EnvironmentProperties envProps;
    private Simulation simulation;

    /**
     * Compiles all assembly programs once per JMH fork.
     */
    @Setup(Level.Trial)
    public void compilePrograms() {
        Instruction.init();
        envProps = new EnvironmentProperties(new int[]{ENV_SIZE, ENV_SIZE}, true);
        Compiler compiler = new Compiler();
        compiledPrograms = new HashMap<>();
        for (Map.Entry<String, String> entry : PROGRAMS.entrySet()) {
            List<String> sourceLines = Arrays.asList(entry.getValue().split("\\r?\\n"));
            try {
                compiledPrograms.put(
                        entry.getKey(),
                        compiler.compile(sourceLines, "bench_" + entry.getKey() + ".s", envProps));
            } catch (CompilationException e) {
                throw new RuntimeException("Failed to compile benchmark program: " + entry.getKey(), e);
            }
        }
    }

    /**
     * Creates a fresh simulation with organisms for each measurement iteration.
     */
    @Setup(Level.Iteration)
    public void setupSimulation() {
        // No organism is born during a measurement, so the namespace flip rate is irrelevant; 0
        // states that and keeps the root provider untouched
        ILabelMatchingStrategy labelMatchingStrategy = new HammingLabelMatchingStrategy(ConfigFactory.parseString("""
                tolerance = 2
                selection-spread = %d
                foreign-reach = 250
                foreign-reach-deduction-per-bit = 50
                namespace-flip-rate = 0
                namespace-bits = 8
                """.formatted(selectionSpread)));
        Environment env = new Environment(envProps, labelMatchingStrategy);

        Config organismConfig = ConfigFactory.parseString("""
                max-energy = %d
                max-entropy = 8191
                max-skips = 100
                error-penalty = 10
                genome-exclude = ["STATE", "STRUCTURE:10"]
                """.formatted(MAX_ENERGY));
        ThermodynamicPolicyManager policyManager =
                new ThermodynamicPolicyManager(ConfigFactory.parseString(THERMODYNAMIC_CONFIG));

        // No parallelism-scaling set: parallelism @Param is used directly to isolate per-P throughput
        simulation = new Simulation(env, policyManager, organismConfig, parallelism);
        // Random source wired exactly as SimulationEngine does it for a production run; organisms
        // derive their own randomness (including stochastic label selection) from its seed.
        IRandomProvider randomProvider = new SeededRandomProvider(42);
        simulation.setRandomProvider(randomProvider);

        ProgramArtifact artifact = compiledPrograms.get(assembly);
        placeOrganisms(env, artifact);
    }

    /**
     * Measures the throughput of a single simulation tick.
     *
     * @return the current tick count (prevents dead-code elimination)
     */
    @Benchmark
    public long tick() {
        simulation.tick();
        return simulation.getCurrentTick();
    }

    /**
     * Shuts down the simulation's worker pool after each iteration.
     */
    @TearDown(Level.Iteration)
    public void teardown() {
        simulation.shutdown();
    }

    /**
     * Places multiple copies of a compiled program into the environment and
     * creates one organism per copy. Each organism gets ownership of its
     * molecules. All copies carry the same label values, as relatives do in a
     * production run, where label values pass unchanged from parent to child.
     */
    private void placeOrganisms(Environment env, ProgramArtifact artifact) {
        Map<int[], Integer> layout = artifact.machineCodeLayout();

        int maxExtent = 0;
        for (int[] coord : layout.keySet()) {
            maxExtent = Math.max(maxExtent, coord[0]);
        }
        int xSpacing = maxExtent + 5;
        int ySpacing = 3;
        int organismsPerRow = ENV_SIZE / xSpacing;

        Random random = new Random(42);

        for (int i = 0; i < organisms; i++) {
            int col = i % organismsPerRow;
            int row = i / organismsPerRow;
            int offsetX = col * xSpacing;
            int offsetY = row * ySpacing;

            int[] startIp = new int[]{offsetX, offsetY};
            Organism organism = Organism.create(simulation, startIp, MAX_ENERGY);

            boolean orphaned = (i + 1L) * orphanedPercent / 100 != (long) i * orphanedPercent / 100;

            for (Map.Entry<int[], Integer> entry : layout.entrySet()) {
                int[] coord = entry.getKey();
                int[] placed = new int[]{
                        (coord[0] + offsetX) % ENV_SIZE,
                        (coord.length > 1 ? coord[1] + offsetY : offsetY) % ENV_SIZE
                };
                int moleculeInt = entry.getValue();
                Molecule mol = Molecule.fromInt(moleculeInt);
                int type = moleculeInt & org.evochora.runtime.Config.TYPE_MASK;

                if (type == org.evochora.runtime.Config.TYPE_LABEL
                        || type == org.evochora.runtime.Config.TYPE_LABELREF) {
                    if (orphaned && type == org.evochora.runtime.Config.TYPE_LABEL) {
                        continue;
                    }
                    int newValue = moleculeInt & org.evochora.runtime.Config.VALUE_MASK;
                    if (type == org.evochora.runtime.Config.TYPE_LABELREF
                            && "REALISTIC".equals(assembly) && random.nextBoolean()) {
                        newValue = newValue ^ (1 << random.nextInt(org.evochora.runtime.Config.VALUE_BITS));
                    }
                    int marker = (moleculeInt & org.evochora.runtime.Config.MARKER_MASK)
                            >>> org.evochora.runtime.Config.MARKER_SHIFT;
                    mol = new Molecule(type, newValue, marker);
                }

                env.setMolecule(mol, organism.getId(), placed);
            }

            simulation.addOrganism(organism);
        }
    }
}
