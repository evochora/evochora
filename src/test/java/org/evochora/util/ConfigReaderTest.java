package org.evochora.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigFactory;

/**
 * The reader of a component's required settings: it returns a setting that is given, and fails for
 * one that is missing with a message that names the component and the setting.
 */
@Tag("unit")
class ConfigReaderTest {

    private static final Config CONFIG = ConfigFactory.parseString("""
        flag = true
        count = 3
        bytes = 5000000000
        factor = 2.5
        name = "queue"
        unset = null
        block { nested = 7 }
        """);

    private final ConfigReader reader = new ConfigReader("Broker 'queue'", CONFIG);

    @Test
    void returnsASettingOfEveryType() {
        assertThat(reader.requiredBoolean("flag")).isTrue();
        assertThat(reader.requiredInt("count")).isEqualTo(3);
        assertThat(reader.requiredLong("bytes")).isEqualTo(5_000_000_000L);
        assertThat(reader.requiredDouble("factor")).isEqualTo(2.5);
        assertThat(reader.requiredString("name")).isEqualTo("queue");
    }

    @Test
    void readsASettingOfANestedBlockByItsPath() {
        assertThat(reader.requiredInt("block.nested")).isEqualTo(7);
    }

    @Test
    void aMissingSettingFailsNamingTheComponentAndTheSetting() {
        assertThatThrownBy(() -> reader.requiredBoolean("absent"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'absent' is missing");
        assertThatThrownBy(() -> reader.requiredInt("block.absent"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'block.absent' is missing");
        assertThatThrownBy(() -> reader.requiredLong("absent")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> reader.requiredDouble("absent")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> reader.requiredString("absent")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anIntBelowItsLowerBoundFailsNamingTheComponentTheSettingAndTheValue() {
        assertThat(reader.requiredInt("count", 3)).isEqualTo(3);
        assertThatThrownBy(() -> reader.requiredInt("count", 4))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'count' must be at least 4, but was 3");
        assertThatThrownBy(() -> reader.requiredInt("absent", 1))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'absent' is missing");
    }

    @Test
    void aSettingSetToNullCountsAsMissing() {
        assertThatThrownBy(() -> reader.requiredString("unset"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'unset' is missing");
    }

    @Test
    void aSettingOfTheWrongTypeIsReportedByTheConfigurationLibrary() {
        assertThatThrownBy(() -> reader.requiredInt("name")).isInstanceOf(ConfigException.WrongType.class);
    }
}
