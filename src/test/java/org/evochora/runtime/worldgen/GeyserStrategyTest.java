package org.evochora.runtime.worldgen;

import org.evochora.runtime.model.EnvironmentProperties;
import org.evochora.runtime.Config;
import org.evochora.runtime.Simulation;
import org.evochora.runtime.internal.services.SeededRandomProvider;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.test.utils.EnvironmentTestUtils;
import com.typesafe.config.ConfigFactory;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Contains unit tests for the {@link GeyserCreator} world generation strategy.
 * These tests verify the logic of geyser placement and energy eruption.
 * They operate on an in-memory environment and do not require external resources.
 */
class GeyserStrategyTest {

    private static GeyserCreator geyser(double fraction, int interval, int amount, int safetyRadius) {
        return new GeyserCreator(new SeededRandomProvider(0L), ConfigFactory.parseMap(Map.of(
                "fraction", fraction, "interval", interval, "energy-amount", amount, "safety-radius", safetyRadius)));
    }

    /**
     * Verifies that the GeyserCreator correctly initializes a geyser source and subsequently
     * places energy in the environment when it erupts. The test checks a 3D environment
     * to ensure the logic is dimension-agnostic.
     * This is a unit test for the geyser world generation logic.
     */
    @Test
    @Tag("unit")
    void initializesGeysersAndPlacesEnergyOnAxisAdjacentCells_inND() {
        // 3D world 3x3x3 to allow neighbors around random geyser locations
        // A world this small cannot be tiled; the row-major layout (tile side 1) keeps the test's cell count.
        Environment env = new Environment(new EnvironmentProperties(new int[]{3, 3, 3}, true), EnvironmentTestUtils.createLabelMatching(), 1);
        // fraction yields 1 geyser for 27 cells, interval=1 to trigger on tick 1, amount=77
        GeyserCreator strat = geyser(0.04, 1, 77, 2);

        // Create mock Simulation
        Simulation sim = mock(Simulation.class);
        when(sim.getEnvironment()).thenReturn(env);

        // First call initializes geysers but does not place energy until tick%interval==0 and >0
        when(sim.getCurrentTick()).thenReturn(0L);
        strat.execute(sim);
        when(sim.getCurrentTick()).thenReturn(1L);
        strat.execute(sim);

        // Verify at least one ENERGY cell exists with the correct amount
        boolean found = false;
        for (int x = 0; x < 3; x++) {
            for (int y = 0; y < 3; y++) {
                for (int z = 0; z < 3; z++) {
                    Molecule m = env.getMolecule(x, y, z);
                    if (m.type() == Config.TYPE_ENERGY && m.toScalarValue() == 77) {
                        found = true;
                        break;
                    }
                }
                if (found) break;
            }
            if (found) break;
        }
        assertThat(found).isTrue();
    }

    /** A fraction that gives no source, 0 included, still places one. */
    @Test
    @Tag("unit")
    void placesAtLeastOneSource() {
        Environment env = EnvironmentTestUtils.createEnvironment(new int[]{32, 32}, true);
        Simulation sim = mock(Simulation.class);
        when(sim.getEnvironment()).thenReturn(env);

        geyser(0.0, 1, 77, 0).execute(sim);

        int[] sources = {0};
        env.forEachOccupiedCellInFlatIndexOrder((flatIndex, molecule, owner) -> sources[0]++);
        assertThat(sources[0]).isEqualTo(1);
    }
}
