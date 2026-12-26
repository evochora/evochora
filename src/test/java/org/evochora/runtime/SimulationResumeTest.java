package org.evochora.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.SplittableRandom;

import org.evochora.runtime.isa.Instruction;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.thermodynamics.ThermodynamicPolicyManager;
import org.evochora.test.utils.EnvironmentTestUtils;
import org.evochora.test.utils.SimulationTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Unit tests for {@link Simulation#forResume(Environment, long, long, LongCollection, ThermodynamicPolicyManager, com.typesafe.config.Config, int)}.
 * <p>
 * Tests the factory method used for resuming simulations from checkpoints.
 */
class SimulationResumeTest {

    private Environment environment;
    private ThermodynamicPolicyManager policyManager;
    private com.typesafe.config.Config organismConfig;

    @BeforeAll
    static void init() {
        Instruction.init();
    }

    @BeforeEach
    void setUp() {
        environment = EnvironmentTestUtils.createEnvironment(new int[]{96, 96}, true);

        // Minimal thermodynamic config for testing
        String thermoConfigStr = """
            default {
              class-name = "org.evochora.runtime.thermodynamics.impl.UniversalThermodynamicPolicy"
              settings {
                base-energy = 1
                base-entropy = 1
              }
            }
            overrides {
              instructions {}
              families {}
            }
            """;
        policyManager = new ThermodynamicPolicyManager(ConfigFactory.parseString(thermoConfigStr));

        organismConfig = SimulationTestUtils.organismConfig();
    }

    // ==================== Basic Factory Method Tests ====================

    @Test
    @Tag("unit")
    void testForResume_SetsCurrentTick() {
        Simulation sim = Simulation.forResume(
            environment,
            5000L,      // currentTick
            100L,       // totalOrganismsCreated
            new LongOpenHashSet(),
            policyManager,
            organismConfig,
            1
        );

        assertThat(sim.getCurrentTick()).isEqualTo(5000L);
    }

    @Test
    @Tag("unit")
    void testForResume_SetsNextOrganismId() {
        Simulation sim = Simulation.forResume(
            environment,
            1000L,
            50L,        // totalOrganismsCreated
            new LongOpenHashSet(),
            policyManager,
            organismConfig,
            1
        );

        // Next organism ID should be totalOrganismsCreated + 1
        int nextId = sim.getNextOrganismId();
        assertThat(nextId).isEqualTo(51);

        // Subsequent call should increment
        int nextId2 = sim.getNextOrganismId();
        assertThat(nextId2).isEqualTo(52);
    }

    @Test
    @Tag("unit")
    void testForResume_EnvironmentIsSet() {
        Simulation sim = Simulation.forResume(
            environment,
            0L,
            0L,
            new LongOpenHashSet(),
            policyManager,
            organismConfig,
            1
        );

        assertThat(sim.getEnvironment()).isSameAs(environment);
    }

    @Test
    @Tag("unit")
    void testForResume_PolicyManagerIsSet() {
        Simulation sim = Simulation.forResume(
            environment,
            0L,
            0L,
            new LongOpenHashSet(),
            policyManager,
            organismConfig,
            1
        );

        assertThat(sim.getPolicyManager()).isSameAs(policyManager);
    }

    @Test
    @Tag("unit")
    void testForResume_OrganismConfigIsSet() {
        Simulation sim = Simulation.forResume(
            environment,
            0L,
            0L,
            new LongOpenHashSet(),
            policyManager,
            organismConfig,
            1
        );

        assertThat(sim.getMaxEnergy()).isEqualTo(organismConfig.getInt("max-energy"));
        assertThat(sim.getMaxEntropy()).isEqualTo(organismConfig.getInt("max-entropy"));
        assertThat(sim.getMaxSkips()).isEqualTo(organismConfig.getInt("max-skips"));
    }

    @Test
    @Tag("unit")
    void testForResume_StartsWithNoOrganisms() {
        Simulation sim = Simulation.forResume(
            environment,
            1000L,
            50L,
            new LongOpenHashSet(),
            policyManager,
            organismConfig,
            1
        );

        assertThat(sim.getOrganisms()).isEmpty();
    }

    @Test
    @Tag("unit")
    void testForResume_StartsWithNoTickPlugins() {
        Simulation sim = Simulation.forResume(
            environment,
            1000L,
            50L,
            new LongOpenHashSet(),
            policyManager,
            organismConfig,
            1
        );

        assertThat(sim.getTickPlugins()).isEmpty();
    }

    // ==================== Integration Tests ====================

    @Test
    @Tag("unit")
    void testForResume_CanAddOrganisms() {
        Simulation sim = Simulation.forResume(
            environment,
            1000L,
            50L,
            new LongOpenHashSet(),
            policyManager,
            organismConfig,
            1
        );

        // Use RestoreBuilder to create an organism
        Organism org = Organism.restore(25, 500L)
            .ip(new int[]{10, 10})
            .dv(new int[]{1, 0})
            .initialPosition(new int[]{5, 5})
            .energy(100)
            .build(sim);

        sim.addOrganism(org);

        assertThat(sim.getOrganisms()).hasSize(1);
        assertThat(sim.getOrganisms().get(0).getId()).isEqualTo(25);
    }

    @Test
    @Tag("unit")
    void testForResume_NewOrganismsGetCorrectIds() {
        Simulation sim = Simulation.forResume(
            environment,
            1000L,
            50L,  // 50 organisms were created in original run
            new LongOpenHashSet(),
            policyManager,
            organismConfig,
            1
        );

        // Create a new organism using normal factory (as if born after resume)
        Organism newOrg = Organism.create(sim, new int[]{0, 0}, 100);

        // New organism should get ID 51 (next after 50)
        assertThat(newOrg.getId()).isEqualTo(51);
    }

    @Test
    @Tag("unit")
    void testForResume_TotalOrganismsCountReflectsResumedState() {
        Simulation sim = Simulation.forResume(
            environment,
            1000L,
            100L,
            new LongOpenHashSet(),
            policyManager,
            organismConfig,
            1
        );

        // Before creating any new organisms, count should be 100
        assertThat(sim.getTotalOrganismsCreatedCount()).isEqualTo(100);

        // After creating one, should be 101
        Organism.create(sim, new int[]{0, 0}, 100);
        assertThat(sim.getTotalOrganismsCreatedCount()).isEqualTo(101);
    }

    // ==================== Edge Cases ====================

    @Test
    @Tag("unit")
    void testForResume_ZeroTotalOrganisms() {
        Simulation sim = Simulation.forResume(
            environment,
            0L,
            0L,  // No organisms created yet
            new LongOpenHashSet(),
            policyManager,
            organismConfig,
            1
        );

        // First organism should get ID 1
        Organism org = Organism.create(sim, new int[]{0, 0}, 100);
        assertThat(org.getId()).isEqualTo(1);
    }

    @Test
    @Tag("unit")
    void testForResume_LargeValues() {
        Simulation sim = Simulation.forResume(
            environment,
            1_000_000_000L,  // 1 billion ticks
            1_000_000L,      // 1 million organisms
            new LongOpenHashSet(),
            policyManager,
            organismConfig,
            1
        );

        assertThat(sim.getCurrentTick()).isEqualTo(1_000_000_000L);
        assertThat(sim.getTotalOrganismsCreatedCount()).isEqualTo(1_000_000);
    }

    @Test
    @Tag("unit")
    void testForResume_RestoresGenomeHashes() {
        LongOpenHashSet genomeHashes = new LongOpenHashSet();
        genomeHashes.add(111L);
        genomeHashes.add(222L);
        genomeHashes.add(333L);

        Simulation sim = Simulation.forResume(
            environment,
            1000L,
            50L,
            genomeHashes,
            policyManager,
            organismConfig,
            1
        );

        assertThat(sim.getTotalUniqueGenomesCount()).isEqualTo(3);
        assertThat(sim.getAllGenomesEverSeen()).containsExactlyInAnyOrder(111L, 222L, 333L);
    }

    @Test
    @Tag("unit")
    void testForResume_NullGenomeHashes_StartsEmpty() {
        Simulation sim = Simulation.forResume(
            environment,
            1000L,
            50L,
            null,
            policyManager,
            organismConfig,
            1
        );

        assertThat(sim.getTotalUniqueGenomesCount()).isEqualTo(0);
    }

    /**
     * A snapshot writes the genome hashes in the order the simulation hands them out, and a resume
     * rebuilds the simulation from that order. The resumed simulation has to hand them out in the
     * same order as the uninterrupted one — right after the resume and after both have discovered
     * further genomes — or a chunk recorded again after a resume differs from the one the run
     * recorded, although it holds the same genomes.
     */
    @Test
    @Tag("unit")
    void testForResume_KeepsTheOrderOfTheGenomeHashes() {
        SplittableRandom random = new SplittableRandom(42);
        Simulation original = new Simulation(environment, policyManager, organismConfig, 1);
        for (int i = 0; i < 2_000; i++) {
            original.registerGenomeHash(random.nextLong());
        }

        long[] written = snapshotOrder(original);
        Simulation resumed = Simulation.forResume(environment, 1000L, 50L, LongArrayList.wrap(written), policyManager, organismConfig, 1);
        assertThat(snapshotOrder(resumed))
                .as("the resumed simulation must hand out the genome hashes in the order it read them")
                .containsExactly(written);

        for (int i = 0; i < 500; i++) {
            long hash = random.nextLong();
            original.registerGenomeHash(hash);
            resumed.registerGenomeHash(hash);
        }
        assertThat(snapshotOrder(resumed))
                .as("after further discoveries the resumed simulation must still hand out the genome"
                        + " hashes in the uninterrupted simulation's order")
                .containsExactly(snapshotOrder(original));
    }

    /** The genome hashes in the order a snapshot of the simulation writes them. */
    private static long[] snapshotOrder(Simulation simulation) {
        return simulation.getGenomesInDiscoveryOrder().toLongArray();
    }
}
