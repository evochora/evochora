package org.evochora.runtime.spi.thermodynamics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.evochora.util.TestKeys.keys;

import java.io.IOException;

import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ThermodynamicPolicyDefinition} reads the entry of a policy and builds the policy with
 * its settings, and how an entry that cannot be read, a class that cannot be used and a constructor that
 * fails are reported.
 */
@Tag("unit")
class ThermodynamicPolicyDefinitionTest {

    /** A policy that keeps the settings it was built with. */
    public static class RecordingPolicy implements IThermodynamicPolicy {
        final Config settings;

        public RecordingPolicy(Config settings) {
            this.settings = settings;
        }

        @Override
        public int baseEnergy() {
            return 0;
        }

        @Override
        public int baseEntropy() {
            return 0;
        }

        @Override
        public Thermodynamics priceEffect(boolean isWrite, int moleculeInt, int ownerId, int actorId) {
            return FREE;
        }
    }

    /** A policy whose construction fails in the way its setting {@code failure} names. */
    public static class ConstructionFailingPolicy extends RecordingPolicy {
        public ConstructionFailingPolicy(Config settings) throws IOException {
            super(settings);
            switch (settings.getString("failure")) {
                case "fault" -> ConfigReader.ofEntry(settings, keys("failure", "size")).requiredInt("size");
                case "argument" -> throw new IllegalArgumentException("test-induced defect");
                case "error" -> throw new LinkageError("test-induced error");
                default -> throw new IOException("test-induced failure");
            }
        }
    }

    /** A policy without the constructor {@code (Config)}. */
    public static class PolicyWithoutConstructor extends RecordingPolicy {
        public PolicyWithoutConstructor() {
            super(ConfigFactory.empty());
        }
    }

    private static ThermodynamicPolicyDefinition.Settings read(String entry) {
        return new ThermodynamicPolicyDefinition.Settings(ConfigReader.named("a.default",
            ConfigFactory.parseString(entry), ThermodynamicPolicyDefinition.Settings.KEYS));
    }

    private static IThermodynamicPolicy build(Class<?> type, String settings) {
        return new ThermodynamicPolicyDefinition("a.default",
            read("{ class-name = \"" + type.getName() + "\", settings { " + settings + " } }")).build();
    }

    @Test
    void anEntryThatCannotBeReadIsNamedWithTheSetting() {
        assertRejected("{ settings {} }", "a.default: setting 'class-name' is missing");
        assertRejected("{ class-name = a.X, settings = 1 }", "a.default: setting 'settings' must be a block, but was 1");
        assertRejected("{ class-name = a.X, settings = 5 }", "a.default: setting 'settings' must be a block, but was 5");
        assertRejected("{ class-name = a.X, settings {}, energy = 1 }",
            "a.default: unknown setting 'energy'. Known settings: class-name, settings");
    }

    private static void assertRejected(String entry, String message) {
        assertThatThrownBy(() -> read(entry)).isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }

    @Test
    void buildsThePolicyWithItsSettings() {
        assertThat(build(RecordingPolicy.class, "size = 3")).isInstanceOfSatisfying(RecordingPolicy.class,
            policy -> assertThat(policy.settings.getInt("size")).isEqualTo(3));
    }

    @Test
    void aClassThatCannotBeUsedIsAFaultOfTheClassName() {
        assertThatThrownBy(() -> new ThermodynamicPolicyDefinition("a.default",
                read("{ class-name = org.example.Missing, settings {} }")).build())
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("a.default: setting 'class-name' names 'org.example.Missing', which is not found");
        assertThatThrownBy(() -> build(String.class, ""))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("a.default: setting 'class-name' names 'java.lang.String', which does not implement "
                + IThermodynamicPolicy.class.getName());
    }

    @Test
    void aFaultOfTheSettingsTheConstructorReadsNamesTheOwnerAndIsTheCause() {
        assertThatThrownBy(() -> build(ConstructionFailingPolicy.class, "failure = fault"))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("a.default: setting 'size' is missing")
            .cause().isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage("setting 'size' is missing");
    }

    @Test
    void anyOtherUncheckedExceptionOfTheConstructorIsPassedOnAsItIs() {
        assertThatThrownBy(() -> build(ConstructionFailingPolicy.class, "failure = argument"))
            .isExactlyInstanceOf(IllegalArgumentException.class).hasMessage("test-induced defect").hasNoCause();
    }

    @Test
    void anythingElseIsTheCauseOfADefectOfTheClass() {
        String message = "Cannot construct the thermodynamic policy class ";
        assertThatThrownBy(() -> build(ConstructionFailingPolicy.class, "failure = error"))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage(message + ConstructionFailingPolicy.class.getName()).hasCauseExactlyInstanceOf(LinkageError.class);
        assertThatThrownBy(() -> build(ConstructionFailingPolicy.class, "failure = checked"))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage(message + ConstructionFailingPolicy.class.getName()).hasCauseExactlyInstanceOf(IOException.class);
        assertThatThrownBy(() -> build(PolicyWithoutConstructor.class, ""))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage(message + PolicyWithoutConstructor.class.getName())
            .hasCauseExactlyInstanceOf(NoSuchMethodException.class);
    }
}
