package org.evochora.datapipeline.api.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link EstimateAssumptions} reads every assumption from the settings of a simulation
 * engine, takes none for granted and rejects a value outside its range.
 */
@Tag("unit")
class EstimateAssumptionsTest {

    private static final Config SETTINGS = ConfigFactory.parseString("""
            memory-estimate {
                organism-density-factor = 0.0001
                cell-occupancy = 0.5
                cell-changes-per-organism-tick = 0.1
                avg-call-stack-depth = 2
                avg-persistent-state-procedures = 8
                avg-data-stack-depth = 2
                avg-location-stack-depth = 1
                generation-ticks = 10000
                max-cells-per-organism = 20000
            }
            """);

    @Test
    void readsEverySetting() {
        assertEquals(new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000),
                EstimateAssumptions.fromConfig(SETTINGS));
    }

    @ParameterizedTest
    @ValueSource(strings = {EstimateAssumptions.ORGANISM_DENSITY_FACTOR, EstimateAssumptions.CELL_OCCUPANCY,
            EstimateAssumptions.CELL_CHANGES_PER_ORGANISM_TICK, EstimateAssumptions.AVG_CALL_STACK_DEPTH,
            EstimateAssumptions.AVG_PERSISTENT_STATE_PROCEDURES, EstimateAssumptions.AVG_DATA_STACK_DEPTH,
            EstimateAssumptions.AVG_LOCATION_STACK_DEPTH, EstimateAssumptions.GENERATION_TICKS,
            EstimateAssumptions.MAX_CELLS_PER_ORGANISM})
    void aMissingSettingIsNamed(String setting) {
        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class,
                () -> EstimateAssumptions.fromConfig(SETTINGS.withoutPath(setting)));
        assertEquals("setting '" + setting + "' is missing", exception.getMessage());
    }

    @Test
    void aMissingBlockIsReportedByItsFirstSetting() {
        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class,
                () -> EstimateAssumptions.fromConfig(SETTINGS.withoutPath(EstimateAssumptions.BLOCK)));
        assertEquals("setting 'memory-estimate.organism-density-factor' is missing", exception.getMessage());
    }

    @Test
    void aBlockThatIsNotABlockIsReportedByItsFirstSetting() {
        Config settings = ConfigFactory.parseString("memory-estimate = 5");
        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class,
                () -> EstimateAssumptions.fromConfig(settings));
        assertEquals("setting 'memory-estimate.organism-density-factor' is missing", exception.getMessage());
    }

    @Test
    void aValueReadOutOfRangeIsRejectedWithItsSetting() {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> EstimateAssumptions.fromConfig(
                        ConfigFactory.parseString("memory-estimate.cell-occupancy = 1.5").withFallback(SETTINGS)));
        assertEquals("memory-estimate.cell-occupancy must lie between 0 and 1, got 1.5", exception.getMessage());
    }

    @Test
    void aValueOutOfRangeIsRejectedWithItsSetting() {
        assertRejected("memory-estimate.organism-density-factor must be a number >= 0, got -0.1",
                () -> new EstimateAssumptions(-0.1, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000));
        assertRejected("memory-estimate.cell-occupancy must lie between 0 and 1, got 1.1",
                () -> new EstimateAssumptions(0.0001, 1.1, 0.1, 2, 8, 2, 1, 10_000, 20_000));
        assertRejected("memory-estimate.cell-changes-per-organism-tick must be a number >= 0, got NaN",
                () -> new EstimateAssumptions(0.0001, 0.5, Double.NaN, 2, 8, 2, 1, 10_000, 20_000));
        assertRejected("memory-estimate.avg-call-stack-depth must be a number >= 0, got -1.0",
                () -> new EstimateAssumptions(0.0001, 0.5, 0.1, -1, 8, 2, 1, 10_000, 20_000));
        assertRejected("memory-estimate.avg-persistent-state-procedures must be a number >= 0, got Infinity",
                () -> new EstimateAssumptions(0.0001, 0.5, 0.1, 2, Double.POSITIVE_INFINITY, 2, 1, 10_000, 20_000));
        assertRejected("memory-estimate.avg-data-stack-depth must be a number >= 0, got -2.0",
                () -> new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, -2, 1, 10_000, 20_000));
        assertRejected("memory-estimate.avg-location-stack-depth must be a number >= 0, got -1.0",
                () -> new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 2, -1, 10_000, 20_000));
        assertRejected("memory-estimate.generation-ticks must be >= 1, got 0",
                () -> new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 2, 1, 0, 20_000));
        assertRejected("memory-estimate.max-cells-per-organism must be >= 1, got 0",
                () -> new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 2, 1, 10_000, 0));
    }

    private static void assertRejected(String message, Runnable construction) {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, construction::run);
        assertEquals(message, exception.getMessage());
    }
}
