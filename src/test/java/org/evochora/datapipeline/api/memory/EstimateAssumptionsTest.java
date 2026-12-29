package org.evochora.datapipeline.api.memory;

import static org.evochora.util.TestKeys.keys;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link EstimateAssumptions} reads every assumption from the settings of a simulation
 * engine, takes none for granted, and rejects a setting it does not know and a value outside its range.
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
        assertEquals(new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000), read(SETTINGS));
    }

    @ParameterizedTest
    @ValueSource(strings = {"organism-density-factor", "cell-occupancy", "cell-changes-per-organism-tick",
            "avg-call-stack-depth", "avg-persistent-state-procedures", "avg-data-stack-depth",
            "avg-location-stack-depth", "generation-ticks", "max-cells-per-organism"})
    void aMissingSettingIsNamed(String setting) {
        assertFault("setting 'memory-estimate." + setting + "' is missing",
                SETTINGS.withoutPath("memory-estimate." + setting));
    }

    @Test
    void aMissingBlockIsNamed() {
        assertFault("setting 'memory-estimate' is missing", ConfigFactory.empty());
    }

    @Test
    void aBlockThatIsNotABlockIsNamed() {
        assertFault("setting 'memory-estimate' must be a block, but was 5", ConfigFactory.parseString("memory-estimate = 5"));
    }

    @Test
    void anUnknownSettingIsNamed() {
        assertFault("unknown setting 'memory-estimate.occupancy'. Known settings: avg-call-stack-depth, "
                + "avg-data-stack-depth, avg-location-stack-depth, avg-persistent-state-procedures, "
                + "cell-changes-per-organism-tick, cell-occupancy, generation-ticks, max-cells-per-organism, "
                + "organism-density-factor",
                ConfigFactory.parseString("memory-estimate.occupancy = 1").withFallback(SETTINGS));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "organism-density-factor | -0.1 | must be a finite number of at least 0, but was -0.1",
            "cell-occupancy | 1.5 | must lie between 0 and 1, but was 1.5",
            "cell-occupancy | -0.5 | must lie between 0 and 1, but was -0.5",
            "cell-changes-per-organism-tick | -1 | must be a finite number of at least 0, but was -1.0",
            "avg-call-stack-depth | -1 | must be a finite number of at least 0, but was -1.0",
            "avg-persistent-state-procedures | -1 | must be a finite number of at least 0, but was -1.0",
            "avg-data-stack-depth | -1 | must be a finite number of at least 0, but was -1.0",
            "avg-location-stack-depth | -1 | must be a finite number of at least 0, but was -1.0",
            "generation-ticks | 0 | must be at least 1, but was 0",
            "max-cells-per-organism | 0 | must be at least 1, but was 0"})
    void aSettingOutOfItsRangeIsRejected(String setting, String value, String fault) {
        assertFault("setting 'memory-estimate." + setting + "' " + fault,
                ConfigFactory.parseString("memory-estimate." + setting + " = " + value).withFallback(SETTINGS));
    }

    @Test
    void aValueOutOfRangeIsRejectedWithItsName() {
        assertRejected("organismDensityFactor must be a finite number of at least 0, but was -0.1",
                () -> new EstimateAssumptions(-0.1, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000));
        assertRejected("cellOccupancy must lie between 0 and 1, but was 1.1",
                () -> new EstimateAssumptions(0.0001, 1.1, 0.1, 2, 8, 2, 1, 10_000, 20_000));
        assertRejected("cellChangesPerOrganismTick must be a finite number of at least 0, but was NaN",
                () -> new EstimateAssumptions(0.0001, 0.5, Double.NaN, 2, 8, 2, 1, 10_000, 20_000));
        assertRejected("avgCallStackDepth must be a finite number of at least 0, but was -1.0",
                () -> new EstimateAssumptions(0.0001, 0.5, 0.1, -1, 8, 2, 1, 10_000, 20_000));
        assertRejected("avgPersistentStateProcedures must be a finite number of at least 0, but was Infinity",
                () -> new EstimateAssumptions(0.0001, 0.5, 0.1, 2, Double.POSITIVE_INFINITY, 2, 1, 10_000, 20_000));
        assertRejected("avgDataStackDepth must be a finite number of at least 0, but was -2.0",
                () -> new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, -2, 1, 10_000, 20_000));
        assertRejected("avgLocationStackDepth must be a finite number of at least 0, but was -1.0",
                () -> new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 2, -1, 10_000, 20_000));
        assertRejected("generationTicks must be at least 1, but was 0",
                () -> new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 2, 1, 0, 20_000));
        assertRejected("maxCellsPerOrganism must be at least 1, but was 0",
                () -> new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 2, 1, 10_000, 0));
    }

    private static EstimateAssumptions read(Config settings) {
        return EstimateAssumptions.read(ConfigReader.ofEntry(settings, keys("memory-estimate")), "memory-estimate");
    }

    private static void assertFault(String message, Config settings) {
        InvalidConfigurationException exception = assertThrows(InvalidConfigurationException.class, () -> read(settings));
        assertEquals(message, exception.getMessage());
    }

    private static void assertRejected(String message, Runnable construction) {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class, construction::run);
        assertEquals(message, exception.getMessage());
    }
}
