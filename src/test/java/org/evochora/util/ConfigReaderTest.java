package org.evochora.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigException;
import com.typesafe.config.ConfigFactory;

/**
 * The reader of a component's required settings: it returns a setting that is given, and fails for
 * one that is missing with a message that names the component and the setting. Built with the keys
 * its block knows, it rejects every other key of the block, and of a nested block it reads; a key
 * is entered into such a list once. An optional setting is returned when it is given, checked like
 * a required one, and is empty when it is missing.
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
    void anIntAboveItsUpperBoundFailsNamingTheComponentTheSettingAndTheValue() {
        assertThat(reader.requiredInt("count", 1, 3)).isEqualTo(3);
        assertThatThrownBy(() -> reader.requiredInt("count", 1, 2))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'count' must be at most 2, but was 3");
        assertThatThrownBy(() -> reader.requiredInt("count", 4, 9))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'count' must be at least 4, but was 3");
    }

    @Test
    void aLongBelowItsLowerBoundFailsNamingTheComponentTheSettingAndTheValue() {
        assertThat(reader.requiredLong("bytes", 5_000_000_000L)).isEqualTo(5_000_000_000L);
        assertThatThrownBy(() -> reader.requiredLong("bytes", 5_000_000_001L))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'bytes' must be at least 5000000001, but was 5000000000");
        assertThatThrownBy(() -> reader.requiredLong("absent", 1))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'absent' is missing");
    }

    @Test
    void aDoubleBelowItsLowerBoundFailsNamingTheComponentTheSettingAndTheValue() {
        assertThat(reader.requiredDouble("factor", 2)).isEqualTo(2.5);
        assertThatThrownBy(() -> reader.requiredDouble("factor", 3))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'factor' must be at least 3, but was 2.5");
        assertThatThrownBy(() -> reader.requiredDouble("absent", 1))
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
    void aKeyBeginningWithXHyphenIsAcceptedWithAnyValueInTheBlockAndInANestedBlock() {
        Config config = ConfigFactory.parseString("""
            flag = true
            x-shared-size = 4
            x-shared-block { size = 4 }
            block {
              nested = 7
              x-own-size = 5
              x-own-block { size = 5 }
            }
            """);

        ConfigReader strict = new ConfigReader("Broker 'queue'", config, keys("flag", "block"));

        assertThat(strict.requiredBoolean("flag")).isTrue();
        assertThat(strict.block("block", keys("nested")).requiredInt("nested")).isEqualTo(7);
    }

    @Test
    void aKeyThatContainsXHyphenElsewhereOrBeginsWithXAloneIsRejected() {
        assertThatThrownBy(() -> new ConfigReader("Broker 'queue'",
                ConfigFactory.parseString("size-x-1 = 1"), keys("flag")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Broker 'queue': unknown setting 'size-x-1' (");
        assertThatThrownBy(() -> new ConfigReader("Broker 'queue'",
                ConfigFactory.parseString("xsize = 1"), keys("flag")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Broker 'queue': unknown setting 'xsize' (");
        ConfigReader outer = new ConfigReader("Broker 'queue'",
                ConfigFactory.parseString("block { nested = 7, xnested = 1 }"), keys("block"));
        assertThatThrownBy(() -> outer.block("block", keys("nested")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Broker 'queue': unknown setting 'block.xnested' (");
    }

    @Test
    void readsARequiredListOfStringsAndAcceptsAnEmptyOne() {
        ConfigReader lists = new ConfigReader("Pipeline", ConfigFactory.parseString("""
            names = [a, b]
            none = []
            unset = null
            """));

        assertThat(lists.requiredStringList("names")).containsExactly("a", "b");
        assertThat(lists.requiredStringList("none")).isEmpty();
        assertThatThrownBy(() -> lists.requiredStringList("absent"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline: setting 'absent' is missing");
        assertThatThrownBy(() -> lists.requiredStringList("unset"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline: setting 'unset' is missing");
    }

    @Test
    void readsARequiredListOfIntsAndAcceptsAnEmptyOne() {
        ConfigReader lists = new ConfigReader("Compile", ConfigFactory.parseString("""
            shape = [64, 32]
            none = []
            unset = null
            words = [a]
            """));

        assertThat(lists.requiredIntList("shape")).containsExactly(64, 32);
        assertThat(lists.requiredIntList("none")).isEmpty();
        assertThatThrownBy(() -> lists.requiredIntList("absent"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Compile: setting 'absent' is missing");
        assertThatThrownBy(() -> lists.requiredIntList("unset"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Compile: setting 'unset' is missing");
        assertThatThrownBy(() -> lists.requiredIntList("words"))
            .isInstanceOf(com.typesafe.config.ConfigException.WrongType.class);
    }

    @Test
    void readsARequiredListOfLongsAndAcceptsAnEmptyOne() {
        ConfigReader lists = new ConfigReader("Storage", ConfigFactory.parseString("""
            levels = [10000000000, 100000]
            none = []
            unset = null
            words = [a]
            """));

        assertThat(lists.requiredLongList("levels")).containsExactly(10_000_000_000L, 100_000L);
        assertThat(lists.requiredLongList("none")).isEmpty();
        assertThatThrownBy(() -> lists.requiredLongList("absent"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Storage: setting 'absent' is missing");
        assertThatThrownBy(() -> lists.requiredLongList("unset"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Storage: setting 'unset' is missing");
        assertThatThrownBy(() -> lists.requiredLongList("words"))
            .isInstanceOf(com.typesafe.config.ConfigException.WrongType.class);
    }

    @Test
    void aFreeBlockIsReturnedAsItStandsWithoutCheckingItsKeys() {
        Config config = ConfigFactory.parseString("""
            services { any-name { className = x }, other { } }
            empty { }
            """);
        ConfigReader strict = new ConfigReader("Pipeline", config, keys("services", "empty"));

        assertThat(strict.freeBlock("services").root().keySet()).containsExactlyInAnyOrder("any-name", "other");
        assertThat(strict.freeBlock("services").getString("any-name.className")).isEqualTo("x");
        assertThat(strict.freeBlock("empty").isEmpty()).isTrue();
    }

    @Test
    void aMissingFreeBlockFailsLikeAMissingSetting() {
        ConfigReader nested = new ConfigReader("Pipeline", ConfigFactory.parseString("""
            outer { unset = null }
            """), keys("outer")).block("outer", keys("unset", "absent"));

        assertThatThrownBy(() -> nested.freeBlock("absent"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline: setting 'outer.absent' is missing");
        assertThatThrownBy(() -> nested.freeBlock("unset"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Pipeline: setting 'outer.unset' is missing");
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

    @Test
    void anOptionalIntIsReturnedWhenPresentAndEmptyWhenMissingOrNull() {
        assertThat(reader.optionalInt("count")).hasValue(3);
        assertThat(reader.optionalInt("absent")).isEmpty();
        assertThat(reader.optionalInt("unset")).isEmpty();
        assertThatThrownBy(() -> reader.optionalInt("name")).isInstanceOf(ConfigException.WrongType.class);
    }

    @Test
    void anOptionalListOfStringsIsReturnedWhenPresentAndEmptyWhenMissing() {
        ConfigReader lists = new ConfigReader("Card", ConfigFactory.parseString("ids = [\"a\", \"b\"], none = []"));

        assertThat(lists.optionalStringList("ids")).hasValue(List.of("a", "b"));
        assertThat(lists.optionalStringList("none")).hasValue(List.of());
        assertThat(lists.optionalStringList("absent")).isEmpty();
        assertThatThrownBy(() -> reader.optionalStringList("block")).isInstanceOf(ConfigException.WrongType.class);
    }

    @Test
    void anOptionalFreeBlockIsReturnedAsItStandsWhenPresentAndEmptyWhenMissing() {
        assertThat(reader.optionalFreeBlock("block")).hasValueSatisfying(block -> assertThat(block.getInt("nested")).isEqualTo(7));
        assertThat(reader.optionalFreeBlock("absent")).isEmpty();
        assertThatThrownBy(() -> reader.optionalFreeBlock("count")).isInstanceOf(ConfigException.WrongType.class);
    }

    @Test
    void anOptionalValueOfAnyTypeIsReturnedAsItStandsWhenPresentAndEmptyWhenMissingOrNull() {
        ConfigReader values = new ConfigReader("Switch", ConfigFactory.parseString(
            "text = fast, number = 3, list = [a, b], block { nested = 7 }, unset = null"));

        assertThat(values.optionalValue("text")).hasValueSatisfying(value -> assertThat(value.unwrapped()).isEqualTo("fast"));
        assertThat(values.optionalValue("number")).hasValueSatisfying(value -> assertThat(value.unwrapped()).isEqualTo(3));
        assertThat(values.optionalValue("list")).hasValueSatisfying(value -> assertThat(value.unwrapped()).isEqualTo(List.of("a", "b")));
        assertThat(values.optionalValue("block")).hasValueSatisfying(value -> assertThat(value.unwrapped()).isEqualTo(Map.of("nested", 7)));
        assertThat(values.optionalValue("absent")).isEmpty();
        assertThat(values.optionalValue("unset")).isEmpty();
    }

    @Test
    void theEntriesOfABlockUnderFreeNamesAreReadInAlphabeticalOrderAndAnEntrySetToNullIsLeftOut() {
        ConfigReader commands = new ConfigReader("Command 'node'", ConfigFactory.parseString("""
            commands {
              show { description = "Shows" }
              run { description = "Runs", x-note = "kept" }
              gone = null
            }
            """));

        List<ConfigReader.Entry> entries = commands.entries("commands", name -> "Command 'node', command '" + name + "'",
            keys("description"));

        assertThat(entries).extracting(ConfigReader.Entry::name).containsExactly("run", "show");
        assertThat(entries.get(0).reader().requiredString("description")).isEqualTo("Runs");
        assertThatThrownBy(() -> entries.get(1).reader().requiredString("switches"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command 'node', command 'show': setting 'switches' is missing");
        assertThat(new ConfigReader("Command 'node'", ConfigFactory.parseString("commands {}"))
            .entries("commands", name -> name, keys("description"))).isEmpty();
    }

    @Test
    void anEntryWithAKeyItDoesNotKnowIsRejectedNamingTheEntrysOwner() {
        ConfigReader commands = new ConfigReader("Command 'node'", ConfigFactory.parseString(
            "commands { run { description = Runs, colour = red } }"));

        assertThatThrownBy(() -> commands.entries("commands", name -> "Command 'node', command '" + name + "'",
                keys("description")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Command 'node', command 'run': unknown setting 'colour' (");
    }

    @Test
    void anEntryThatIsNoBlockIsRejectedNamingTheEntrysOwner() {
        ConfigReader commands = new ConfigReader("Command 'node'", ConfigFactory.parseString("commands { run = text }"));

        assertThatThrownBy(() -> commands.entries("commands", name -> "Command 'node', command '" + name + "'",
                keys("description")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Command 'node', command 'run': the entry is no block but string (");
    }

    @Test
    void theNamesOfTheEntriesOfAnOptionalBlockAreReadInAlphabeticalOrderAndAnEntrySetToNullIsLeftOut() {
        ConfigReader switches = new ConfigReader("Command 'node', switch 'pipeline'", ConfigFactory.parseString("""
            choices { standard = [a, b], none = [], dense { interval = 5 }, gone = null }
            empty {}
            list = [a, b]
            """));

        assertThat(switches.optionalEntryNames("choices")).hasValue(List.of("dense", "none", "standard"));
        assertThat(switches.optionalEntryNames("empty")).hasValue(List.of());
        assertThat(switches.optionalEntryNames("absent")).isEmpty();
        assertThatThrownBy(() -> switches.optionalEntryNames("list"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command 'node', switch 'pipeline': setting 'list' must be a block of named entries, but is list");
    }

    @Test
    void aMissingOrNullBlockOfEntriesFailsLikeAMissingSetting() {
        ConfigReader empty = new ConfigReader("Command 'node'", ConfigFactory.parseString("commands = null"));

        assertThatThrownBy(() -> empty.entries("commands", name -> name, keys("description")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command 'node': setting 'commands' is missing");
        assertThatThrownBy(() -> empty.entries("absent", name -> name, keys("description")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command 'node': setting 'absent' is missing");
    }

    @Test
    void theOneEntryOfAGivenNameIsReadWithoutLookingAtTheOthers() {
        ConfigReader resources = new ConfigReader("Command 'inspect'", ConfigFactory.parseString("""
            resources {
              "a.storage" { className = "a.Storage" }
              faulty { colour = red }
              broken = text
              gone = null
            }
            """));

        assertThat(resources.entry("resources", "a.storage", "Command 'inspect', resource 'a.storage'", keys("className")))
            .hasValueSatisfying(entry -> assertThat(entry.requiredString("className")).isEqualTo("a.Storage"));
        assertThat(resources.entry("resources", "absent", "owner", keys("className"))).isEmpty();
        assertThat(resources.entry("resources", "gone", "owner", keys("className"))).isEmpty();
        assertThat(resources.entry("resources", "a", "owner", keys("className")))
            .as("a name with a dot is a key, not a path").isEmpty();
    }

    @Test
    void theOneEntryOfAGivenNameNamesItsOwnerInItsMessages() {
        ConfigReader resources = new ConfigReader("Command 'inspect'", ConfigFactory.parseString("""
            resources { storage { settings {} }, faulty { colour = red }, broken = text }
            """));

        assertThatThrownBy(() -> resources.entry("resources", "storage", "Command 'inspect', resource 'storage'",
                keys("className", "settings")).orElseThrow().requiredString("className"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command 'inspect', resource 'storage': setting 'className' is missing");
        assertThatThrownBy(() -> resources.entry("resources", "faulty", "Command 'inspect', resource 'faulty'",
                keys("className")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Command 'inspect', resource 'faulty': unknown setting 'colour' (");
        assertThatThrownBy(() -> resources.entry("resources", "broken", "Command 'inspect', resource 'broken'",
                keys("className")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Command 'inspect', resource 'broken': the entry is no block but string (");
    }

    @Test
    void theOneEntryOfAMissingOrNullBlockFailsLikeAMissingSetting() {
        ConfigReader empty = new ConfigReader("Command 'inspect'", ConfigFactory.parseString("resources = null"));

        assertThatThrownBy(() -> empty.entry("resources", "storage", "owner", keys("className")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command 'inspect': setting 'resources' is missing");
        assertThatThrownBy(() -> empty.entry("absent", "storage", "owner", keys("className")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Command 'inspect': setting 'absent' is missing");
    }

    @Test
    void aValueThatBreaksARuleOfItsOwnIsReportedByTheFullPathOfTheSetting() {
        assertThat(reader.invalid("name", "must be a path, but was queue"))
            .isExactlyInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'name' must be a path, but was queue");
        assertThat(reader.block("block", keys("nested")).invalid("nested", "must be even, but was 7"))
            .isExactlyInstanceOf(IllegalArgumentException.class)
            .hasMessage("Broker 'queue': setting 'block.nested' must be even, but was 7");
    }

    @Test
    void aListThatBeginsWithAnotherKnowsTheKeysOfBothAndLeavesTheOtherAsItIs() {
        ConfigReader.Keys base = keys("flag");
        ConfigReader.Keys extended = new ConfigReader.Keys(base);
        extended.add("count");
        Config config = ConfigFactory.parseString("flag = true, count = 3");

        ConfigReader strict = new ConfigReader("Broker 'queue'", config, extended);

        assertThat(strict.requiredBoolean("flag")).isTrue();
        assertThat(strict.requiredInt("count")).isEqualTo(3);
        assertThatThrownBy(() -> new ConfigReader("Broker 'queue'", config, base))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Broker 'queue': unknown setting 'count' (");
    }

    @Test
    void aKeyOfTheListAnotherBeginsWithCannotBeEnteredAgain() {
        ConfigReader.Keys extended = new ConfigReader.Keys(keys("flag"));

        assertThatThrownBy(() -> extended.add("flag"))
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
