package org.evochora.util;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.evochora.util.TestKeys.keys;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The reader of a component's required settings: it returns a setting that is given, and fails for
 * one that is missing or of another type with a message that names the owner and the setting. Built with the keys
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

    private final ConfigReader reader = ConfigReader.namedWithoutKeyCheck("Broker 'queue'", CONFIG);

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
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'absent' is missing");
        assertThatThrownBy(() -> reader.requiredInt("block.absent"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'block.absent' is missing");
        assertThatThrownBy(() -> reader.requiredLong("absent")).isInstanceOf(InvalidConfigurationException.class);
        assertThatThrownBy(() -> reader.requiredDouble("absent")).isInstanceOf(InvalidConfigurationException.class);
        assertThatThrownBy(() -> reader.requiredString("absent")).isInstanceOf(InvalidConfigurationException.class);
    }

    @Test
    void anIntBelowItsLowerBoundFailsNamingTheComponentTheSettingAndTheValue() {
        assertThat(reader.requiredInt("count", 3)).isEqualTo(3);
        assertThatThrownBy(() -> reader.requiredInt("count", 4))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'count' must be at least 4, but was 3");
        assertThatThrownBy(() -> reader.requiredInt("absent", 1))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'absent' is missing");
    }

    @Test
    void anIntAboveItsUpperBoundFailsNamingTheComponentTheSettingAndTheValue() {
        assertThat(reader.requiredInt("count", 1, 3)).isEqualTo(3);
        assertThatThrownBy(() -> reader.requiredInt("count", 1, 2))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'count' must be at most 2, but was 3");
        assertThatThrownBy(() -> reader.requiredInt("count", 4, 9))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'count' must be at least 4, but was 3");
    }

    @Test
    void aLongBelowItsLowerBoundFailsNamingTheComponentTheSettingAndTheValue() {
        assertThat(reader.requiredLong("bytes", 5_000_000_000L)).isEqualTo(5_000_000_000L);
        assertThatThrownBy(() -> reader.requiredLong("bytes", 5_000_000_001L))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'bytes' must be at least 5000000001, but was 5000000000");
        assertThatThrownBy(() -> reader.requiredLong("absent", 1))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'absent' is missing");
    }

    @Test
    void aSizeIsReadWithAUnitAndAsANumberOfBytes() {
        ConfigReader sizes = ConfigReader.ofEntry(ConfigFactory.parseString("""
            binary = 20MiB
            decimal = "256 MB"
            fraction = 1.5KiB
            plain = 1500
            text = "1500"
            none = 0
            """), keys("binary", "decimal", "fraction", "plain", "text", "none", "absent"));

        assertThat(sizes.requiredBytes("binary", 1)).isEqualTo(20 * 1024 * 1024);
        assertThat(sizes.requiredBytes("decimal", 1)).isEqualTo(256_000_000);
        assertThat(sizes.requiredBytes("fraction", 1)).isEqualTo(1536);
        assertThat(sizes.requiredBytes("plain", 1500, 1500)).isEqualTo(1500);
        assertThat(sizes.requiredBytes("text", 1)).isEqualTo(1500);
        assertThat(sizes.requiredBytes("none", 0)).isZero();
        assertFault(() -> sizes.requiredBytes("absent", 0), "setting 'absent' is missing");
    }

    @Test
    void aSizeOutOfItsBoundsFailsNamingItAsItIsWritten() {
        ConfigReader sizes = ConfigReader.ofEntry(ConfigFactory.parseString("small = 1KiB, negative = -1"), keys("small", "negative"));

        assertFault(() -> sizes.requiredBytes("small", 1025), "setting 'small' must be at least 1025, but was 1KiB");
        assertFault(() -> sizes.requiredBytes("small", 0, 1023), "setting 'small' must be at most 1023, but was 1KiB");
        assertFault(() -> sizes.requiredBytes("negative", 0), "setting 'negative' must be at least 0, but was -1");
    }

    @Test
    void aValueThatIsNoSizeFailsNamingIt() {
        ConfigReader sizes = ConfigReader.ofEntry(ConfigFactory.parseString("""
            word = much
            unit = 5parsecs
            negative = -1MB
            fraction = 1.5
            flag = true
            list = [1MB]
            """), keys("word", "unit", "negative", "fraction", "flag", "list"));
        String fault = "' must be a size, but was ";

        assertFault(() -> sizes.requiredBytes("word", 0), "setting 'word" + fault + "\"much\"");
        assertFault(() -> sizes.requiredBytes("unit", 0), "setting 'unit" + fault + "\"5parsecs\"");
        assertFault(() -> sizes.requiredBytes("negative", 0), "setting 'negative" + fault + "\"-1MB\"");
        assertFault(() -> sizes.requiredBytes("fraction", 0), "setting 'fraction" + fault + "1.5");
        assertFault(() -> sizes.requiredBytes("flag", 0), "setting 'flag" + fault + "true");
        assertFault(() -> sizes.requiredBytes("list", 0), "setting 'list" + fault + "a list");
    }

    @Test
    void aDurationIsReadWithAUnitAsMilliseconds() {
        ConfigReader times = times("""
            seconds = 30s
            milliseconds = 500ms
            micros = 2000us
            words = 5 minutes
            days = 2d
            none = 0
            text = "0"
            """);

        assertThat(times.requiredDuration("seconds", 1)).isEqualTo(30_000);
        assertThat(times.requiredDuration("milliseconds", 500, 500)).isEqualTo(500);
        assertThat(times.requiredDuration("micros", 1)).isEqualTo(2);
        assertThat(times.requiredDuration("words", 1)).isEqualTo(300_000);
        assertThat(times.requiredDuration("days", 1)).isEqualTo(172_800_000);
        assertThat(times.requiredDuration("none", 0)).isZero();
        assertThat(times.requiredDuration("text", 0)).isZero();
        assertThat(times.requiredDuration("none", TimeUnit.SECONDS, 0)).isZero();
        assertThat(times.requiredDuration("seconds", TimeUnit.SECONDS, 30_000, 30_000)).isEqualTo(30_000);
        assertFault(() -> times.requiredDuration("absent", 0), "setting 'absent' is missing");
    }

    @Test
    void aValueThatIsNoDurationFailsNamingIt() {
        ConfigReader times = times("""
            word = soon
            unit = 5 fortnights
            fraction = 1.5 fortnights
            flag = true
            list = [1s]
            """);

        String fault = "' must be a duration, but was ";
        assertFault(() -> times.requiredDuration("word", 0), "setting 'word" + fault + "\"soon\"");
        assertFault(() -> times.requiredDuration("unit", 0), "setting 'unit" + fault + "\"5 fortnights\"");
        assertFault(() -> times.requiredDuration("fraction", 0), "setting 'fraction" + fault + "\"1.5 fortnights\"");
        assertFault(() -> times.requiredDuration("flag", 0), "setting 'flag" + fault + "true");
        assertFault(() -> times.requiredDuration("list", 0), "setting 'list" + fault + "a list");
    }

    @ParameterizedTest
    @ValueSource(strings = {"15", "-1", "1.5", "\"15\""})
    void aNumberWithoutAUnitOtherThanZeroIsNoDuration(String number) {
        ConfigReader times = times("time = " + number);

        assertFault(() -> times.requiredDuration("time", 0),
            "setting 'time' must be a duration with a unit, but was " + number.replace("\"", ""));
        assertFault(() -> times.requiredDuration("time", TimeUnit.SECONDS, 0),
            "setting 'time' must be a duration with a unit, but was " + number.replace("\"", ""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.5s", "1.0s", "1e3ms"})
    void aDurationIsWrittenAsAWholeNumber(String duration) {
        assertFault(() -> times("time = " + duration).requiredDuration("time", 0),
            "setting 'time' must be a whole number with a unit, but was " + duration);
    }

    @Test
    void aDurationIsAWholeNumberOfMilliseconds() {
        ConfigReader times = times("time = 500us");

        assertFault(() -> times.requiredDuration("time", 1),
            "setting 'time' must be a whole number of milliseconds, but was 500us");
        assertFault(() -> times.requiredDuration("time", TimeUnit.SECONDS, 1000),
            "setting 'time' must be a whole number of milliseconds, but was 500us");
    }

    @Test
    void aDurationOutOfItsBoundsFailsNamingItAsItIsWritten() {
        ConfigReader times = times("none = 0, long = 30d, negative = -3s");

        assertFault(() -> times.requiredDuration("none", 1), "setting 'none' must be at least 1ms, but was 0");
        assertFault(() -> times.requiredDuration("negative", 0), "setting 'negative' must be at least 0ms, but was -3s");
        assertFault(() -> times.requiredDuration("long", 0, Integer.MAX_VALUE),
            "setting 'long' must be at most 2147483647ms, but was 30d");
    }

    @Test
    void aDurationOfWholeSecondsNamesItsBoundsInSeconds() {
        ConfigReader times = times("half = 500ms, more = 1500ms, long = 11s");

        assertFault(() -> times.requiredDuration("half", TimeUnit.SECONDS, 1000),
            "setting 'half' must be at least 1s, but was 500ms");
        assertFault(() -> times.requiredDuration("more", TimeUnit.SECONDS, 1000, 1000),
            "setting 'more' must be a whole number of seconds, but was 1500ms");
        assertFault(() -> times.requiredDuration("long", TimeUnit.SECONDS, 0, 10_000),
            "setting 'long' must be at most 10s, but was 11s");
    }

    /** The library would cut such a duration down without a word, or say that it is none. */
    @ParameterizedTest
    @ValueSource(strings = {"106752d", "300000d", "9223372036855ms", "99999999999999999999s"})
    void aDurationThatNoLongHoldsInNanosecondsIsTooLong(String duration) {
        ConfigReader times = times("time = " + duration + ", negative = -" + duration);

        assertFault(() -> times.requiredDuration("time", 0),
            "setting 'time' must be at most 9223372036854ms, but was " + duration);
        assertFault(() -> times.requiredDuration("time", TimeUnit.SECONDS, 0),
            "setting 'time' must be at most 9223372036s, but was " + duration);
        assertFault(() -> times.requiredDuration("time", 0, 1000),
            "setting 'time' must be at most 1000ms, but was " + duration);
        assertFault(() -> times.requiredDuration("negative", 0),
            "setting 'negative' must be at least 0ms, but was -" + duration);
    }

    @Test
    void theLongestDurationIsTaken() {
        assertThat(times("time = 9223372036854ms").requiredDuration("time", 0)).isEqualTo(9_223_372_036_854L);
    }

    @Test
    void aDoubleBelowItsLowerBoundFailsNamingTheComponentTheSettingAndTheValue() {
        assertThat(reader.requiredDouble("factor", 2)).isEqualTo(2.5);
        assertThatThrownBy(() -> reader.requiredDouble("factor", 3))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'factor' must be at least 3, but was 2.5");
        assertThatThrownBy(() -> reader.requiredDouble("absent", 1))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'absent' is missing");
    }

    @Test
    void aDoubleAboveItsUpperBoundFailsNamingTheComponentTheSettingAndTheValue() {
        assertThat(reader.requiredDouble("factor", 2, 3)).isEqualTo(2.5);
        assertFault(() -> reader.requiredDouble("factor", 0, 2),
            "Broker 'queue': setting 'factor' must be at most 2, but was 2.5");
        assertFault(() -> reader.requiredDouble("factor", 3, 4),
            "Broker 'queue': setting 'factor' must be at least 3, but was 2.5");
    }

    @Test
    void aDoubleThatIsNotFiniteIsAFaultWithAndWithoutBounds() {
        ConfigReader numbers = ConfigReader.ofEntry(ConfigFactory.parseString(
            "none = NaN, endless = Infinity, negative = -Infinity"), keys("none", "endless", "negative"));

        assertFault(() -> numbers.requiredDouble("none"), "setting 'none' must be a finite number, but was NaN");
        assertFault(() -> numbers.requiredDouble("negative"), "setting 'negative' must be a finite number, but was -Infinity");
        assertFault(() -> numbers.requiredDouble("endless", 0), "setting 'endless' must be a finite number, but was Infinity");
        assertFault(() -> numbers.requiredDouble("none", 0, 1), "setting 'none' must be a finite number, but was NaN");
    }

    @Test
    void aSettingSetToNullCountsAsMissing() {
        assertThatThrownBy(() -> reader.requiredString("unset"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'unset' is missing");
    }

    @Test
    void aSettingOfTheWrongTypeFailsNamingTheOwnerTheSettingTheTypeAndTheValue() {
        assertFault(() -> reader.requiredBoolean("count"), "Broker 'queue': setting 'count' must be a boolean, but was 3");
        assertFault(() -> reader.requiredInt("name"), "Broker 'queue': setting 'name' must be an integer, but was \"queue\"");
        assertFault(() -> reader.requiredLong("flag"), "Broker 'queue': setting 'flag' must be an integer, but was true");
        assertFault(() -> reader.requiredDouble("name"), "Broker 'queue': setting 'name' must be a number, but was \"queue\"");
        assertFault(() -> reader.requiredString("block"), "Broker 'queue': setting 'block' must be a string, but was a block");
        assertFault(() -> reader.freeBlock("flag"), "Broker 'queue': setting 'flag' must be a block, but was true");
        assertFault(() -> reader.block("name", keys("nested")),
            "Broker 'queue': setting 'name' must be a block, but was \"queue\"");
        assertFault(() -> reader.entries("count", name -> name, keys("nested")),
            "Broker 'queue': setting 'count' must be a block, but was 3");
        assertFault(() -> reader.block("block", keys("nested")).requiredBoolean("nested"),
            "Broker 'queue': setting 'block.nested' must be a boolean, but was 7");
    }

    @Test
    void anIntegerIsReadFromANumberWithoutAFractionAndFromAStringThatHoldsOne() {
        ConfigReader numbers = ConfigReader.ofEntry(ConfigFactory.parseString("point = 2.0, power = 1e3, text = \"12\""), keys("point", "power", "text"));

        assertThat(numbers.requiredInt("point")).isEqualTo(2);
        assertThat(numbers.requiredLong("power")).isEqualTo(1000);
        assertThat(numbers.requiredInt("text")).isEqualTo(12);
    }

    @Test
    void aNumberWithAFractionIsNoInteger() {
        assertFault(() -> reader.requiredInt("factor"), "Broker 'queue': setting 'factor' must be an integer, but was 2.5");
        assertFault(() -> reader.requiredLong("factor"), "Broker 'queue': setting 'factor' must be an integer, but was 2.5");
        assertFault(() -> reader.optional("factor", reader::requiredInt), "Broker 'queue': setting 'factor' must be an integer, but was 2.5");
    }

    @Test
    void anIntegerOutsideTheRangeOfItsTypeFailsNamingTheRange() {
        ConfigReader numbers = ConfigReader.ofEntry(ConfigFactory.parseString("""
            limits = [-2147483648, 2147483647]
            tooLong = 1e19
            outside = [1, 99999999999]
            """), keys("limits", "tooLong", "outside"));

        assertThat(numbers.requiredIntList("limits")).containsExactly(Integer.MIN_VALUE, Integer.MAX_VALUE);
        assertFault(() -> reader.requiredInt("bytes"), "Broker 'queue': setting 'bytes' must be an integer "
            + "between -2147483648 and 2147483647, but was 5000000000");
        assertFault(() -> numbers.requiredLong("tooLong"), "setting 'tooLong' must be an integer "
            + "between -9223372036854775808 and 9223372036854775807, but was 1e19");
        assertFault(() -> numbers.requiredIntList("outside"), "setting 'outside' must be a list of integers "
            + "between -2147483648 and 2147483647, but was a list with 99999999999");
    }

    @Test
    void aListWithAnElementOfTheWrongTypeFailsWithoutShowingWhatABlockOrAListHolds() {
        ConfigReader lists = ConfigReader.ofEntry(ConfigFactory.parseString("""
            blocks = [a, { password = secret }]
            lists = [1, [2]]
            fractions = [1, 2.5]
            """), keys("blocks", "lists", "fractions"));

        assertFault(() -> lists.requiredStringList("blocks"),
            "setting 'blocks' must be a list of strings, but was a list with a block");
        assertFault(() -> lists.requiredIntList("lists"), "setting 'lists' must be a list of integers, but was a list with a list");
        assertFault(() -> lists.requiredLongList("fractions"),
            "setting 'fractions' must be a list of integers, but was a list with 2.5");
    }

    @Test
    void aReaderWithoutAnOwnerBeginsItsMessagesWithTheSetting() {
        assertFault(() -> ConfigReader.ofEntry(CONFIG, keys("flag", "count", "bytes", "factor", "name", "unset", "block")).requiredString("absent"), "setting 'absent' is missing");
        assertFault(() -> ConfigReader.ofEntry(CONFIG, keys("flag", "count", "bytes", "factor", "name", "unset", "block")).requiredInt("count", 4), "setting 'count' must be at least 4, but was 3");
        assertFault(() -> ConfigReader.ofEntry(CONFIG, keys("flag", "count", "bytes", "factor", "name", "unset", "block")).block("block", keys("other")),
            "unknown setting 'block.nested'. Known settings: other");
        assertFault(() -> ConfigReader.ofEntry(ConfigFactory.parseString("zeta = 1"), keys("flag", "count")),
            "unknown setting 'zeta'. Known settings: count, flag");
    }

    @Test
    void aReaderWithKnownKeysAcceptsABlockOfKnownKeys() {
        ConfigReader strict = ConfigReader.named("Broker 'queue'", ConfigFactory.parseString("""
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

        assertThatThrownBy(() -> ConfigReader.named("Broker 'queue'", config, keys("flag", "count")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': unknown setting 'alpha'. Known settings: count, flag");
    }

    @Test
    void aKeySetToNullIsCheckedLikeAnyKey() {
        Config config = ConfigFactory.parseString("unset = null");

        assertThatThrownBy(() -> ConfigReader.named("Broker 'queue'", config, keys("flag")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("Broker 'queue': unknown setting 'unset'. Known settings: ");
        ConfigReader strict = ConfigReader.named("Broker 'queue'", config, keys("unset"));
        assertThatThrownBy(() -> strict.requiredString("unset"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'unset' is missing");
    }

    @Test
    void aNestedBlockIsReadByAReaderThatNamesItsSettingsByTheirFullPath() {
        ConfigReader.Keys known = keys("flag", "count", "bytes", "factor", "name", "unset", "block");
        ConfigReader nested = ConfigReader.named("Broker 'queue'", CONFIG, known).block("block", keys("nested", "absent"));

        assertThat(nested.requiredInt("nested")).isEqualTo(7);
        assertThatThrownBy(() -> nested.requiredInt("absent"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'block.absent' is missing");
        assertThatThrownBy(() -> nested.requiredInt("nested", 8))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'block.nested' must be at least 8, but was 7");
    }

    @Test
    void aNestedBlockWithAnUnknownKeyIsRejectedNamingTheKeyByItsFullPath() {
        assertThatThrownBy(() -> reader.block("block", keys("other")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': unknown setting 'block.nested'. Known settings: other");
    }

    @Test
    void aMissingNestedBlockFailsLikeAMissingSetting() {
        assertThatThrownBy(() -> reader.block("absent", keys("nested")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'absent' is missing");
        assertThatThrownBy(() -> reader.block("unset", keys("nested")))
            .isInstanceOf(InvalidConfigurationException.class)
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

        ConfigReader strict = ConfigReader.named("Broker 'queue'", config, keys("flag", "block"));

        assertThat(strict.requiredBoolean("flag")).isTrue();
        assertThat(strict.block("block", keys("nested")).requiredInt("nested")).isEqualTo(7);
    }

    @Test
    void aKeyThatContainsXHyphenElsewhereOrBeginsWithXAloneIsRejected() {
        assertThatThrownBy(() -> ConfigReader.named("Broker 'queue'",
                ConfigFactory.parseString("size-x-1 = 1"), keys("flag")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("Broker 'queue': unknown setting 'size-x-1'. Known settings: ");
        assertThatThrownBy(() -> ConfigReader.named("Broker 'queue'",
                ConfigFactory.parseString("xsize = 1"), keys("flag")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("Broker 'queue': unknown setting 'xsize'. Known settings: ");
        ConfigReader outer = ConfigReader.named("Broker 'queue'",
                ConfigFactory.parseString("block { nested = 7, xnested = 1 }"), keys("block"));
        assertThatThrownBy(() -> outer.block("block", keys("nested")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("Broker 'queue': unknown setting 'block.xnested'. Known settings: ");
    }

    @Test
    void readsARequiredListOfStringsAndAcceptsAnEmptyOne() {
        ConfigReader lists = ConfigReader.namedWithoutKeyCheck("Pipeline", ConfigFactory.parseString("""
            names = [a, b]
            none = []
            unset = null
            """));

        assertThat(lists.requiredStringList("names")).containsExactly("a", "b");
        assertThat(lists.requiredStringList("none")).isEmpty();
        assertThatThrownBy(() -> lists.requiredStringList("absent"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Pipeline: setting 'absent' is missing");
        assertThatThrownBy(() -> lists.requiredStringList("unset"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Pipeline: setting 'unset' is missing");
    }

    @Test
    void readsARequiredListOfIntsAndAcceptsAnEmptyOne() {
        ConfigReader lists = ConfigReader.namedWithoutKeyCheck("Compile", ConfigFactory.parseString("""
            shape = [64, 32]
            none = []
            unset = null
            words = [a]
            """));

        assertThat(lists.requiredIntList("shape")).containsExactly(64, 32);
        assertThat(lists.requiredIntList("none")).isEmpty();
        assertThatThrownBy(() -> lists.requiredIntList("absent"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Compile: setting 'absent' is missing");
        assertThatThrownBy(() -> lists.requiredIntList("unset"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Compile: setting 'unset' is missing");
        assertFault(() -> lists.requiredIntList("words"),
            "Compile: setting 'words' must be a list of integers, but was a list with \"a\"");
    }

    @Test
    void readsARequiredListOfLongsAndAcceptsAnEmptyOne() {
        ConfigReader lists = ConfigReader.namedWithoutKeyCheck("Storage", ConfigFactory.parseString("""
            levels = [10000000000, 100000]
            none = []
            unset = null
            words = [a]
            """));

        assertThat(lists.requiredLongList("levels")).containsExactly(10_000_000_000L, 100_000L);
        assertThat(lists.requiredLongList("none")).isEmpty();
        assertThatThrownBy(() -> lists.requiredLongList("absent"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Storage: setting 'absent' is missing");
        assertThatThrownBy(() -> lists.requiredLongList("unset"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Storage: setting 'unset' is missing");
        assertFault(() -> lists.requiredLongList("words"),
            "Storage: setting 'words' must be a list of integers, but was a list with \"a\"");
    }

    @Test
    void aFreeBlockIsReturnedAsItStandsWithoutCheckingItsKeys() {
        Config config = ConfigFactory.parseString("""
            services { any-name { class-name = x }, other { } }
            empty { }
            """);
        ConfigReader strict = ConfigReader.named("Pipeline", config, keys("services", "empty"));

        assertThat(strict.freeBlock("services").root().keySet()).containsExactlyInAnyOrder("any-name", "other");
        assertThat(strict.freeBlock("services").getString("any-name.class-name")).isEqualTo("x");
        assertThat(strict.freeBlock("empty").isEmpty()).isTrue();
    }

    @Test
    void aMissingFreeBlockFailsLikeAMissingSetting() {
        ConfigReader nested = ConfigReader.named("Pipeline", ConfigFactory.parseString("""
            outer { unset = null }
            """), keys("outer")).block("outer", keys("unset", "absent"));

        assertThatThrownBy(() -> nested.freeBlock("absent"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Pipeline: setting 'outer.absent' is missing");
        assertThatThrownBy(() -> nested.freeBlock("unset"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Pipeline: setting 'outer.unset' is missing");
    }

    @Test
    void aReaderWithoutKnownKeysAcceptsAnyKey() {
        ConfigReader lenient = ConfigReader.namedWithoutKeyCheck("Broker 'queue'", ConfigFactory.parseString("anything = 1"));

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
    void anOptionalValueIsReadWhenPresentAndEmptyWhenMissingOrNull() {
        assertThat(reader.optional("count", reader::requiredInt)).hasValue(3);
        assertThat(reader.optional("bytes", reader::requiredLong)).hasValue(5_000_000_000L);
        assertThat(reader.optional("name", reader::requiredString)).hasValue("queue");
        assertThat(reader.optional("absent", reader::requiredInt)).isEmpty();
        assertThat(reader.optional("unset", reader::requiredInt)).isEmpty();
    }

    @Test
    void anOptionalListIsReadWhenPresentAnEmptyOneIncludedAndEmptyWhenMissing() {
        ConfigReader lists = reader("ids = [a, b], ticks = [5000000000, 1], none = []");

        assertThat(lists.optional("ids", lists::requiredStringList)).hasValue(List.of("a", "b"));
        assertThat(lists.optional("ticks", lists::requiredLongList)).hasValue(List.of(5_000_000_000L, 1L));
        assertThat(lists.optional("none", lists::requiredStringList)).hasValue(List.of());
        assertThat(lists.optional("absent", lists::requiredStringList)).isEmpty();
    }

    @Test
    void anOptionalBlockIsReadByAReaderOfItsOwnOrAsItStandsWhenPresentAndEmptyWhenMissingOrNull() {
        assertThat(reader.optional("block", key -> reader.block(key, keys("nested"))))
            .hasValueSatisfying(block -> assertThat(block.requiredInt("nested")).isEqualTo(7));
        assertThat(reader.optional("block", reader::freeBlock))
            .hasValueSatisfying(block -> assertThat(block.getInt("nested")).isEqualTo(7));
        assertThat(reader.optional("absent", reader::freeBlock)).isEmpty();
        assertThat(reader.optional("unset", key -> reader.block(key, keys("nested")))).isEmpty();
    }

    @Test
    void anOptionalSettingThatIsPresentIsRefusedAsTheMethodThatReadsItRefusesIt() {
        assertFault(() -> reader.optional("name", reader::requiredInt),
            "Broker 'queue': setting 'name' must be an integer, but was \"queue\"");
        assertFault(() -> reader.optional("name", reader::requiredLong),
            "Broker 'queue': setting 'name' must be an integer, but was \"queue\"");
        assertFault(() -> reader.optional("name", reader::requiredLongList),
            "Broker 'queue': setting 'name' must be a list of integers, but was \"queue\"");
        assertFault(() -> reader.optional("block", reader::requiredString),
            "Broker 'queue': setting 'block' must be a string, but was a block");
        assertFault(() -> reader.optional("block", reader::requiredStringList),
            "Broker 'queue': setting 'block' must be a list of strings, but was a block");
        assertFault(() -> reader.optional("count", reader::freeBlock),
            "Broker 'queue': setting 'count' must be a block, but was 3");
        assertFault(() -> reader.optional("block", key -> reader.block(key, keys("other"))),
            "Broker 'queue': unknown setting 'block.nested'. Known settings: other");
    }

    @Test
    void theElementsOfAListAreReadByTheirPlacesInItsOrder() {
        ConfigReader lists = reader("outer { list = [{ a = 1 }, { a = 2, x-own = 3 }, {}], none = [] }").block("outer", keys("list", "none"));

        List<ConfigReader> elements = lists.elements("list", keys("a"));

        assertThat(elements).hasSize(3);
        assertThat(elements.get(0).requiredInt("a")).isEqualTo(1);
        assertThat(elements.get(1).requiredInt("a")).isEqualTo(2);
        assertFault(() -> elements.get(2).requiredInt("a"), "Resource 'storage': outer.list[2]: setting 'a' is missing");
        assertThat(lists.elements("none", keys("a"))).isEmpty();
    }

    @Test
    void anElementOfAnEntryIsNamedByItsPlaceAlone() {
        ConfigReader entry = ConfigReader.ofEntry(ConfigFactory.parseString("list = [{}]"), keys("list"));

        assertFault(() -> entry.elements("list", keys("a")).get(0).requiredInt("a"), "list[0]: setting 'a' is missing");
    }

    @Test
    void aListWhoseElementsCannotBeReadIsAFault() {
        ConfigReader lists = reader("unknown = [{ a = 1 }, { b = 2 }], mixed = [{}, 5], unset = [null], text = no-list");

        assertFault(() -> lists.elements("unknown", keys("a")),
            "Resource 'storage': unknown[1]: unknown setting 'b'. Known settings: a");
        assertFault(() -> lists.elements("mixed", keys("a")),
            "Resource 'storage': mixed[1]: the element must be a block, but was 5");
        assertFault(() -> lists.elements("unset", keys("a")),
            "Resource 'storage': unset[0]: the element must be a block, but was null");
        assertFault(() -> lists.elements("text", keys("a")),
            "Resource 'storage': setting 'text' must be a list of blocks, but was \"no-list\"");
        assertFault(() -> lists.elements("absent", keys("a")), "Resource 'storage': setting 'absent' is missing");
    }

    @Test
    void anOrderOfEntriesNamesSomeAndTheOthersFollowInAlphabeticalOrder() {
        ConfigReader orders = ConfigReader.ofEntry(ConfigFactory.parseString("some = [d, b], none = [], all = [a, d, c, b]"), keys("some", "none", "all"));
        // An order of its own, which the result must not take over
        Set<String> entries = new LinkedHashSet<>(List.of("c", "d", "b", "a"));

        assertThat(orders.requiredEntryOrder("some", "commands", entries)).containsExactly("d", "b", "a", "c");
        assertThat(orders.requiredEntryOrder("none", "commands", entries)).containsExactly("a", "b", "c", "d");
        assertThat(orders.requiredEntryOrder("all", "commands", entries)).containsExactly("a", "d", "c", "b");
    }

    @Test
    void anOrderOfEntriesThatNamesNoEntryOrOneTwiceIsAFault() {
        ConfigReader orders = ConfigReader.namedWithoutKeyCheck("Entry", ConfigFactory.parseString(
            "unknown = [a, x], twice = [b, a, b], text = a"));
        Set<String> entries = new LinkedHashSet<>(List.of("b", "a"));

        assertFault(() -> orders.requiredEntryOrder("unknown", "commands", entries),
            "Entry: setting 'unknown' names 'x', which has no entry under commands. Entries: a, b");
        assertFault(() -> orders.requiredEntryOrder("twice", "commands", entries), "Entry: setting 'twice' names 'b' twice");
        assertFault(() -> orders.requiredEntryOrder("absent", "commands", entries), "Entry: setting 'absent' is missing");
        assertFault(() -> orders.requiredEntryOrder("text", "commands", entries),
            "Entry: setting 'text' must be a list of strings, but was \"a\"");
    }

    @Test
    void aSelectionOfEntriesHoldsOnlyTheNamedOnesInTheOrderOfTheList() {
        ConfigReader lists = ConfigReader.namedWithoutKeyCheck("Entry", ConfigFactory.parseString(
            "some = [d, b], none = [], unknown = [a, x], twice = [b, a, b]"));
        Set<String> entries = Set.of("a", "b", "c", "d");

        assertThat(lists.requiredEntrySelection("some", "plugins", entries)).containsExactly("d", "b");
        assertThat(lists.requiredEntrySelection("none", "plugins", entries)).isEmpty();
        assertFault(() -> lists.requiredEntrySelection("unknown", "plugins", entries),
            "Entry: setting 'unknown' names 'x', which has no entry under plugins. Entries: a, b, c, d");
        assertFault(() -> lists.requiredEntrySelection("twice", "plugins", entries), "Entry: setting 'twice' names 'b' twice");
        assertFault(() -> lists.requiredEntrySelection("absent", "plugins", entries), "Entry: setting 'absent' is missing");
    }

    @Test
    void anOrderInANestedBlockNamesTheBlockOfItsEntriesByItsFullPath() {
        ConfigReader.Keys keys = new ConfigReader.Keys();
        String order = keys.add("order");
        ConfigReader nested = ConfigReader.ofEntry(ConfigFactory.parseString("help.order = [x]"), keys("help")).block("help", keys);

        assertFault(() -> nested.requiredEntryOrder(order, "commands", Set.of("a")),
            "setting 'help.order' names 'x', which has no entry under help.commands. Entries: a");
    }

    @Test
    void aBlockThatKnowsNoKeyRejectsEveryKeyAndSaysSo() {
        assertFault(() -> ConfigReader.named("Entry", ConfigFactory.parseString("size = 1"), new ConfigReader.Keys()),
            "Entry: unknown setting 'size'. Known settings: none");
    }

    @Test
    void anOptionalValueOfAnyTypeIsReturnedAsItStandsWhenPresentAndEmptyWhenMissingOrNull() {
        ConfigReader values = ConfigReader.namedWithoutKeyCheck("Switch", ConfigFactory.parseString(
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
        ConfigReader commands = ConfigReader.namedWithoutKeyCheck("Command 'node'", ConfigFactory.parseString("""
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
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Command 'node', command 'show': setting 'switches' is missing");
        assertThat(ConfigReader.namedWithoutKeyCheck("Command 'node'", ConfigFactory.parseString("commands {}"))
            .entries("commands", name -> name, keys("description"))).isEmpty();
    }

    @Test
    void anEntryWithAKeyItDoesNotKnowIsRejectedNamingTheEntrysOwner() {
        ConfigReader commands = ConfigReader.namedWithoutKeyCheck("Command 'node'", ConfigFactory.parseString(
            "commands { run { description = Runs, colour = red } }"));

        assertThatThrownBy(() -> commands.entries("commands", name -> "Command 'node', command '" + name + "'",
                keys("description")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("Command 'node', command 'run': unknown setting 'colour'. Known settings: ");
    }

    @Test
    void anEntryThatIsNoBlockIsRejectedNamingTheEntrysOwner() {
        ConfigReader commands = ConfigReader.namedWithoutKeyCheck("Command 'node'", ConfigFactory.parseString("commands { run = text }"));

        assertThatThrownBy(() -> commands.entries("commands", name -> "Command 'node', command '" + name + "'",
                keys("description")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Command 'node', command 'run': the entry must be a block, but was \"text\"");
    }

    @Test
    void theNamesOfTheEntriesOfAnOptionalBlockAreReadInAlphabeticalOrderAndAnEntrySetToNullIsLeftOut() {
        ConfigReader switches = ConfigReader.namedWithoutKeyCheck("Command 'node', switch 'pipeline'", ConfigFactory.parseString("""
            choices { standard = [a, b], none = [], dense { interval = 5 }, gone = null }
            empty {}
            list = [a, b]
            """));

        assertThat(switches.optionalEntryNames("choices")).hasValue(List.of("dense", "none", "standard"));
        assertThat(switches.optionalEntryNames("empty")).hasValue(List.of());
        assertThat(switches.optionalEntryNames("absent")).isEmpty();
        assertThatThrownBy(() -> switches.optionalEntryNames("list"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Command 'node', switch 'pipeline': setting 'list' must be a block of named entries, but was a list");
    }

    @Test
    void aMissingOrNullBlockOfEntriesFailsLikeAMissingSetting() {
        ConfigReader empty = ConfigReader.namedWithoutKeyCheck("Command 'node'", ConfigFactory.parseString("commands = null"));

        assertThatThrownBy(() -> empty.entries("commands", name -> name, keys("description")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Command 'node': setting 'commands' is missing");
        assertThatThrownBy(() -> empty.entries("absent", name -> name, keys("description")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Command 'node': setting 'absent' is missing");
    }

    @Test
    void theOneEntryOfAGivenNameIsReadWithoutLookingAtTheOthers() {
        ConfigReader resources = ConfigReader.namedWithoutKeyCheck("Command 'inspect'", ConfigFactory.parseString("""
            resources {
              "a.storage" { class-name = "a.Storage" }
              faulty { colour = red }
              broken = text
              gone = null
            }
            """));

        assertThat(resources.entry("resources", "a.storage", "Command 'inspect', resource 'a.storage'", keys("class-name")))
            .hasValueSatisfying(entry -> assertThat(entry.requiredString("class-name")).isEqualTo("a.Storage"));
        assertThat(resources.entry("resources", "absent", "owner", keys("class-name"))).isEmpty();
        assertThat(resources.entry("resources", "gone", "owner", keys("class-name"))).isEmpty();
        assertThat(resources.entry("resources", "a", "owner", keys("class-name")))
            .as("a name with a dot is a key, not a path").isEmpty();
    }

    @Test
    void theOneEntryOfAGivenNameNamesItsOwnerInItsMessages() {
        ConfigReader resources = ConfigReader.namedWithoutKeyCheck("Command 'inspect'", ConfigFactory.parseString("""
            resources { storage { settings {} }, faulty { colour = red }, broken = text }
            """));

        assertThatThrownBy(() -> resources.entry("resources", "storage", "Command 'inspect', resource 'storage'",
                keys("class-name", "settings")).orElseThrow().requiredString("class-name"))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Command 'inspect', resource 'storage': setting 'class-name' is missing");
        assertThatThrownBy(() -> resources.entry("resources", "faulty", "Command 'inspect', resource 'faulty'",
                keys("class-name")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("Command 'inspect', resource 'faulty': unknown setting 'colour'. Known settings: ");
        assertThatThrownBy(() -> resources.entry("resources", "broken", "Command 'inspect', resource 'broken'",
                keys("class-name")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Command 'inspect', resource 'broken': the entry must be a block, but was \"text\"");
    }

    @Test
    void theOneEntryOfAMissingOrNullBlockFailsLikeAMissingSetting() {
        ConfigReader empty = ConfigReader.namedWithoutKeyCheck("Command 'inspect'", ConfigFactory.parseString("resources = null"));

        assertThatThrownBy(() -> empty.entry("resources", "storage", "owner", keys("class-name")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Command 'inspect': setting 'resources' is missing");
        assertThatThrownBy(() -> empty.entry("absent", "storage", "owner", keys("class-name")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Command 'inspect': setting 'absent' is missing");
    }

    @Test
    void aValueThatBreaksARuleOfItsOwnIsReportedByTheFullPathOfTheSetting() {
        assertThat(reader.invalid("name", "must be a path, but was queue"))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'name' must be a path, but was queue");
        assertThat(reader.block("block", keys("nested")).invalid("nested", "must be even, but was 7"))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'block.nested' must be even, but was 7");
    }

    @Test
    void aListThatBeginsWithAnotherKnowsTheKeysOfBothAndLeavesTheOtherAsItIs() {
        ConfigReader.Keys base = keys("flag");
        ConfigReader.Keys extended = new ConfigReader.Keys(base);
        extended.add("count");
        Config config = ConfigFactory.parseString("flag = true, count = 3");

        ConfigReader strict = ConfigReader.named("Broker 'queue'", config, extended);

        assertThat(strict.requiredBoolean("flag")).isTrue();
        assertThat(strict.requiredInt("count")).isEqualTo(3);
        assertThatThrownBy(() -> ConfigReader.named("Broker 'queue'", config, base))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("Broker 'queue': unknown setting 'count'. Known settings: ");
    }

    @Test
    void aKeyOfTheListAnotherBeginsWithCannotBeEnteredAgain() {
        ConfigReader.Keys extended = new ConfigReader.Keys(keys("flag"));

        assertThatThrownBy(() -> extended.add("flag"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("Key 'flag' is entered twice");
    }

    @Test
    void theNameOfAClassIsReadWithoutLoadingTheClass() {
        ConfigReader names = ConfigReader.ofEntry(ConfigFactory.parseString("class-name = org.example.Missing"), keys("class-name", "absent"));

        assertThat(names.requiredClassName("class-name").name()).isEqualTo("org.example.Missing");
        assertFault(() -> names.requiredClassName("absent"), "setting 'absent' is missing");
    }

    @Test
    void aClassThatIsNotFoundOrOfTheWrongKindIsAFaultOfTheSettingByItsFullPath() {
        ConfigReader init = reader("init { class-name = org.example.Missing, other = java.lang.String }")
            .block("init", keys("class-name", "other"));

        assertFault(() -> init.requiredClassName("class-name").load(Runnable.class),
            "Resource 'storage': setting 'init.class-name' names 'org.example.Missing', which is not found");
        assertFault(() -> init.requiredClassName("other").load(Runnable.class),
            "Resource 'storage': setting 'init.other' names 'java.lang.String', which does not implement java.lang.Runnable");
        assertThat(init.requiredClassName("other").load(CharSequence.class)).isEqualTo(String.class);
    }

    @Test
    void aRuleBrokenByAMissingSettingIsReportedWithoutFailingItself() {
        assertThat(reader.invalid("absent", "is needed here"))
            .isExactlyInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Broker 'queue': setting 'absent' is needed here");
    }

    private static ConfigReader reader(String settings) {
        return ConfigReader.namedWithoutKeyCheck("Resource 'storage'", ConfigFactory.parseString(settings));
    }

    /** The reader of a block that knows every key it holds, and {@code absent}. */
    private static ConfigReader times(String settings) {
        Config block = ConfigFactory.parseString(settings);
        ConfigReader.Keys known = keys("absent");
        block.root().keySet().forEach(known::add);
        return ConfigReader.ofEntry(block, known);
    }

    /** Asserts that a call fails for a fault of the configuration with exactly the given message. */
    private static void assertFault(ThrowingCallable call, String message) {
        assertThatThrownBy(call).isExactlyInstanceOf(InvalidConfigurationException.class).hasMessage(message);
    }

    /** The keys a block knows, entered in the order given. */}
