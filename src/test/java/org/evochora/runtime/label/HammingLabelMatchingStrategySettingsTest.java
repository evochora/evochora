package org.evochora.runtime.label;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;

import org.evochora.runtime.Config;
import org.evochora.runtime.internal.services.SeededRandomProvider;
import org.evochora.runtime.model.EnvironmentProperties;
import org.evochora.runtime.model.OrganismRandom;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that the {@link HammingLabelMatchingStrategy} works with every one of its settings, and that settings it
 * cannot use are rejected with a message that names the setting.
 */
@Tag("unit")
class HammingLabelMatchingStrategySettingsTest {

    private static final com.typesafe.config.Config COMPLETE = ConfigFactory.parseString("""
        tolerance = 3
        selection-spread = 7
        foreign-reach = -1
        foreign-reach-deduction-per-bit = 9
        namespace-flip-rate = 0.25
        namespace-bits = 12
        """);

    private static HammingLabelMatchingStrategy with(String changed) {
        return new HammingLabelMatchingStrategy(ConfigFactory.parseString(changed).withFallback(COMPLETE));
    }

    @Test
    void worksWithEverySetting() {
        HammingLabelMatchingStrategy strategy = with("foreign-reach = 100, namespace-flip-rate = 1, namespace-bits = 1");
        EnvironmentProperties environment = new EnvironmentProperties(new int[]{1024, 32}, false);
        strategy.initialize(environment);
        int value = 0b1000;
        int own = 1;
        strategy.addLabel(value, environment.toFlatIndex(new int[]{10, 0}), own);
        strategy.addLabel(value, environment.toFlatIndex(new int[]{20, 0}), own);
        int foreign = environment.toFlatIndex(new int[]{500, 0});
        strategy.addLabel(~value & Config.VALUE_MASK, foreign, 2);

        assertThat(strategy.valuesMatch(value, value ^ 0b111)).as("tolerance 3").isTrue();
        assertThat(strategy.valuesMatch(value, value ^ 0b1111)).as("tolerance 3").isFalse();

        Set<Integer> targets = new HashSet<>();
        for (int tick = 0; tick < 100; tick++) {
            OrganismRandom random = new OrganismRandom(own);
            random.beginTick(tick);
            targets.add(strategy.findTarget(value, own, new int[]{0, 0}, random));
        }
        assertThat(targets).as("a selection spread draws among duplicates").hasSize(2);

        int oneBitOff = ~value & Config.VALUE_MASK ^ 1;
        assertThat(strategy.findTarget(oneBitOff, own, new int[]{500 - 91, 0}, new OrganismRandom(own)))
            .as("a reach of 100 less 9 for one bit").isEqualTo(foreign);
        assertThat(strategy.findTarget(oneBitOff, own, new int[]{500 - 92, 0}, new OrganismRandom(own))).isEqualTo(-1);

        assertThat(strategy.birthMask(new SeededRandomProvider(42L))).as("a flip at every birth, of the uppermost bit alone")
            .isEqualTo(1 << (Config.VALUE_BITS - 1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tolerance", "selection-spread", "foreign-reach", "foreign-reach-deduction-per-bit",
        "namespace-flip-rate", "namespace-bits"})
    void aMissingSettingIsNamed(String setting) {
        assertThatThrownBy(() -> new HammingLabelMatchingStrategy(COMPLETE.withoutPath(setting)))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @ParameterizedTest
    @ValueSource(strings = {"tolerance = 0", "tolerance = 20", "selection-spread = 0", "foreign-reach = 0",
        "foreign-reach-deduction-per-bit = 0", "namespace-flip-rate = 0", "namespace-flip-rate = 1", "namespace-bits = 1",
        "namespace-bits = 20"})
    void aValueAtItsBoundIsAccepted(String changed) {
        assertThat(with(changed)).isNotNull();
    }

    /** Each case changes the complete settings into some that cannot be used. */
    static Stream<Arguments> unusableSettings() {
        return Stream.of(
            Arguments.of("unknown = 1", "unknown setting 'unknown'. Known settings: foreign-reach, "
                + "foreign-reach-deduction-per-bit, namespace-bits, namespace-flip-rate, selection-spread, tolerance"),
            Arguments.of("tolerance = -1", "setting 'tolerance' must be at least 0, but was -1"),
            Arguments.of("tolerance = 21", "setting 'tolerance' must be at most 20, but was 21"),
            Arguments.of("selection-spread = -1", "setting 'selection-spread' must be at least 0, but was -1"),
            Arguments.of("foreign-reach-deduction-per-bit = -1",
                "setting 'foreign-reach-deduction-per-bit' must be at least 0, but was -1"),
            Arguments.of("namespace-flip-rate = -0.1", "setting 'namespace-flip-rate' must lie between 0 and 1, but was -0.1"),
            Arguments.of("namespace-flip-rate = 1.5", "setting 'namespace-flip-rate' must lie between 0 and 1, but was 1.5"),
            Arguments.of("namespace-bits = 0", "setting 'namespace-bits' must be at least 1, but was 0"),
            Arguments.of("namespace-bits = 21", "setting 'namespace-bits' must be at most 20, but was 21"));
    }

    @ParameterizedTest
    @MethodSource("unusableSettings")
    void settingsTheStrategyCannotUseAreRejected(String changed, String message) {
        assertThatThrownBy(() -> with(changed)).isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }
}
