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
 * one that is missing with a message that names the component and the setting. Built with the keys
 * its block knows, it rejects every other key of the block, and of a nested block it reads; a key
 * is entered into such a list once.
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

    @Test
    void aReaderWithKnownKeysAcceptsABlockOfKnownKeys() {
        ConfigReader strict = new ConfigReader("Broker 'queue'", ConfigFactory.parseString("""
            flag = true
            count = 3
            """), keys("flag", "count", "absent"));

        assertThat(strict.requiredBoolean("flag")).isTrue();
        assertThat(strict.requiredInt("count")).isEqualTo(3);
    }

    @Test
    void aReaderWithKnownKeysRejectsAnUnknownKeyNamingTheComponentTheKeyAndTheKnownKeys() {
        Config config = ConfigFactory.parseString("""
            flag = true
            zeta = 1
            alpha = 2
            """);

        assertThatThrownBy(() -> new ConfigReader("Broker 'queue'", config, keys("flag", "count")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Broker 'queue': unknown setting 'alpha' (")
            .hasMessageEndingWith("). Known settings: count, flag")
            .hasMessageContaining(config.root().get("alpha").origin().description());
    }

    @Test
    void aKeySetToNullIsCheckedLikeAnyKey() {
        Config config = ConfigFactory.parseString("unset = null");

        assertThatThrownBy(() -> new ConfigReader("Broker 'queue'", config, keys("flag")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Broker 'queue': unknown setting 'unset' (");
        ConfigReader strict = new ConfigReader("Broker 'queue'", config, keys("unset"));
        assertThatThrownBy(() -> strict.requiredString("unset"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'unset' is missing");
    }

    @Test
    void aNestedBlockIsReadByAReaderThatNamesItsSettingsByTheirFullPath() {
        ConfigReader.Keys known = keys("flag", "count", "bytes", "factor", "name", "unset", "block");
        ConfigReader nested = new ConfigReader("Broker 'queue'", CONFIG, known).block("block", keys("nested", "absent"));

        assertThat(nested.requiredInt("nested")).isEqualTo(7);
        assertThatThrownBy(() -> nested.requiredInt("absent"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'block.absent' is missing");
        assertThatThrownBy(() -> nested.requiredInt("nested", 8))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'block.nested' must be at least 8, but was 7");
    }

    @Test
    void aNestedBlockWithAnUnknownKeyIsRejectedNamingTheKeyByItsFullPath() {
        assertThatThrownBy(() -> reader.block("block", keys("other")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Broker 'queue': unknown setting 'block.nested' (")
            .hasMessageEndingWith("). Known settings: other");
    }

    @Test
    void aMissingNestedBlockFailsLikeAMissingSetting() {
        assertThatThrownBy(() -> reader.block("absent", keys("nested")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'absent' is missing");
        assertThatThrownBy(() -> reader.block("unset", keys("nested")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'unset' is missing");
    }

    @Test
    void aReaderWithoutKnownKeysAcceptsAnyKey() {
        ConfigReader lenient = new ConfigReader("Broker 'queue'", ConfigFactory.parseString("anything = 1"));

        assertThat(lenient.requiredInt("anything")).isEqualTo(1);
    }

    @Test
    void aKeyEnteredTwiceIsRejectedNamingIt() {
        ConfigReader.Keys keys = new ConfigReader.Keys();
        assertThat(keys.add("flag")).isEqualTo("flag");

        assertThatThrownBy(() -> keys.add("flag"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Key 'flag' is entered twice");
    }

    /** The keys a block knows, entered in the order given. */
    private static ConfigReader.Keys keys(String... names) {
        ConfigReader.Keys keys = new ConfigReader.Keys();
        for (String name : names) {
            keys.add(name);
        }
        return keys;
    }
}
