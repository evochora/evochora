package org.evochora.runtime.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.evochora.util.TestKeys.keys;

import java.io.IOException;

import org.evochora.runtime.label.ExactLabelMatchingStrategy;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link LabelMatchingStrategyDefinition} reads the block {@code label-matching} and builds the
 * strategy with its settings, and how a block that cannot be read, a class that cannot be used and a
 * constructor that fails are reported.
 */
@Tag("unit")
class LabelMatchingStrategyDefinitionTest {

    /** A strategy that keeps the settings it was built with. */
    public static class RecordingStrategy extends ExactLabelMatchingStrategy {
        final Config settings;

        public RecordingStrategy(Config settings) {
            super(settings);
            this.settings = settings;
        }
    }

    /** A strategy whose construction fails in the way its setting {@code failure} names. */
    public static class ConstructionFailingStrategy extends ExactLabelMatchingStrategy {
        public ConstructionFailingStrategy(Config settings) throws IOException {
            super(settings);
            switch (settings.getString("failure")) {
                case "fault" -> ConfigReader.ofEntry(settings, keys("failure", "size")).requiredInt("size");
                case "argument" -> throw new IllegalArgumentException("test-induced defect");
                case "error" -> throw new LinkageError("test-induced error");
                default -> throw new IOException("test-induced failure");
            }
        }
    }

    /** A strategy without the constructor {@code (Config)}. */
    public static class StrategyWithoutConstructor extends ExactLabelMatchingStrategy {
        public StrategyWithoutConstructor() {
            super(ConfigFactory.empty());
        }
    }

    private static LabelMatchingStrategyDefinition read(String block) {
        return LabelMatchingStrategyDefinition.read(ConfigFactory.parseString(block));
    }

    private static ILabelMatchingStrategy build(Class<?> type, String settings) {
        return read("{ class-name = \"" + type.getName() + "\", settings { " + settings + " } }").build();
    }

    @Test
    void aBlockThatCannotBeReadIsNamedWithTheSetting() {
        assertRejected("{ settings {} }", "label-matching: setting 'class-name' is missing");
        assertRejected("{ class-name = a.X, settings = 1 }", "label-matching: setting 'settings' must be a block, but was 1");
        assertRejected("{ class-name = a.X, settings = 5 }", "label-matching: setting 'settings' must be a block, but was 5");
        assertRejected("{ class-name = a.X, settings {}, tolerance = 1 }",
            "label-matching: unknown setting 'tolerance'. Known settings: class-name, settings");
    }

    private static void assertRejected(String block, String message) {
        assertThatThrownBy(() -> read(block)).isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }

    @Test
    void buildsTheStrategyWithItsSettings() {
        assertThat(build(RecordingStrategy.class, "size = 3")).isInstanceOfSatisfying(RecordingStrategy.class,
            strategy -> assertThat(strategy.settings.getInt("size")).isEqualTo(3));
    }

    @Test
    void aClassThatCannotBeUsedIsAFaultOfTheClassName() {
        assertThatThrownBy(() -> read("{ class-name = org.example.Missing, settings {} }").build())
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("label-matching: setting 'class-name' names 'org.example.Missing', which is not found");
        assertThatThrownBy(() -> build(String.class, ""))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("label-matching: setting 'class-name' names 'java.lang.String', which does not implement "
                + ILabelMatchingStrategy.class.getName());
    }

    @Test
    void aFaultOfTheSettingsTheConstructorReadsNamesTheBlockAndIsTheCause() {
        assertThatThrownBy(() -> build(ConstructionFailingStrategy.class, "failure = fault"))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("label-matching: setting 'size' is missing")
            .cause().isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage("setting 'size' is missing");
    }

    @Test
    void anyOtherUncheckedExceptionOfTheConstructorIsPassedOnAsItIs() {
        assertThatThrownBy(() -> build(ConstructionFailingStrategy.class, "failure = argument"))
            .isExactlyInstanceOf(IllegalArgumentException.class).hasMessage("test-induced defect").hasNoCause();
    }

    @Test
    void anythingElseIsTheCauseOfADefectOfTheClass() {
        String message = "Cannot construct the label matching strategy class ";
        assertThatThrownBy(() -> build(ConstructionFailingStrategy.class, "failure = error"))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage(message + ConstructionFailingStrategy.class.getName()).hasCauseExactlyInstanceOf(LinkageError.class);
        assertThatThrownBy(() -> build(ConstructionFailingStrategy.class, "failure = checked"))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage(message + ConstructionFailingStrategy.class.getName()).hasCauseExactlyInstanceOf(IOException.class);
        assertThatThrownBy(() -> build(StrategyWithoutConstructor.class, ""))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage(message + StrategyWithoutConstructor.class.getName())
            .hasCauseExactlyInstanceOf(NoSuchMethodException.class);
    }
}
