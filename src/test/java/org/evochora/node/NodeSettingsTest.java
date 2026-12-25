package org.evochora.node;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.node.spi.ProcessDefinition;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that the {@link Node.Settings} read the block {@code node} completely and strictly: the startup
 * sequence, every entry of {@code processes} with its keys, and the rules that tie the sequence to
 * the entries.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class NodeSettingsTest {

    private static final Config COMPLETE = ConfigFactory.parseString("""
        startup-sequence = [broker, pipeline, http]
        processes {
          broker { class-name = "a.Broker", settings { port = 1 } }
          pipeline { class-name = "a.Pipeline", settings {} }
          http {
            class-name = "a.Http"
            settings { host = "localhost" }
            require { service-manager = "pipeline", gone = null }
          }
          unused { class-name = "a.Unused", settings {} }
          removed = null
        }
        """);

    private static Node.Settings settings(Config node) {
        return new Node.Settings(ConfigReader.namedWithoutKeyCheck("Node", node));
    }

    @Test
    void readsTheProcessesOfTheSequenceInItsOrder() {
        Node.Settings settings = settings(COMPLETE);

        assertThat(settings.startupSequence).extracting(ProcessDefinition::name)
            .containsExactly("broker", "pipeline", "http");
        assertThat(settings.startupSequence.get(2).requires()).as("a name set to null is not required")
            .containsExactlyEntriesOf(Map.of("service-manager", "pipeline"));
    }

    @Test
    void anEmptySequenceStartsNothing() {
        Node.Settings settings = settings(
            ConfigFactory.parseString("startup-sequence = []").withFallback(COMPLETE));

        assertThat(settings.startupSequence).isEmpty();
    }

    @Test
    void theSequenceIsRequired() {
        assertThatThrownBy(() -> settings(COMPLETE.withoutPath("startup-sequence")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'startup-sequence' is missing");
    }

    @Test
    void theProcessesAreRequired() {
        assertThatThrownBy(() -> settings(COMPLETE.withoutPath("processes")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'processes' is missing");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Node: unknown setting 'other'.*")
    void anUnknownSettingOfTheBlockIsRejected() {
        assertThatThrownBy(() -> new Node(ConfigFactory.parseString("other = 1").withFallback(COMPLETE)))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("Node: unknown setting 'other'")
            .hasMessageEndingWith("Known settings: processes, startup-sequence");
    }

    @Test
    void theClassNameOfAProcessIsRequired() {
        assertThatThrownBy(() -> settings(COMPLETE.withoutPath("processes.unused.class-name")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Process 'unused': setting 'class-name' is missing");
    }

    @Test
    void theSettingsOfAProcessAreRequired() {
        assertThatThrownBy(() -> settings(COMPLETE.withoutPath("processes.pipeline.settings")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Process 'pipeline': setting 'settings' is missing");
    }

    @Test
    void anUnknownSettingOfAProcessIsRejected() {
        Config config = ConfigFactory.parseString("processes.broker.enabled = true").withFallback(COMPLETE);

        assertThatThrownBy(() -> settings(config))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("Process 'broker': unknown setting 'enabled'")
            .hasMessageEndingWith("Known settings: class-name, require, settings");
    }

    @Test
    void aProcessThatIsNoBlockIsRejected() {
        Config config = ConfigFactory.parseString("processes.broker = 1").withFallback(COMPLETE);

        assertThatThrownBy(() -> settings(config))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Process 'broker': the entry must be a block, but was 1");
    }

    @Test
    void aRequireThatIsNoBlockIsRejected() {
        Config config = ConfigFactory.parseString("processes.http.require = \"pipeline\"").withFallback(COMPLETE);

        assertThatThrownBy(() -> settings(config))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Process 'http': setting 'require' must be a block of named entries, "
                + "but was \"pipeline\"");
    }

    @Test
    void aRequiredNameThatIsNoStringIsRejected() {
        Config config = ConfigFactory.parseString("processes.http.require.service-manager = [pipeline]")
            .withFallback(COMPLETE);

        assertThatThrownBy(() -> settings(config))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Process 'http': setting 'require.service-manager' must be a string, but was a list");
    }

    @Test
    void aNameTwiceInTheSequenceIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, pipeline, broker]").withFallback(COMPLETE);

        assertThatThrownBy(() -> settings(config))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'startup-sequence' names 'broker' twice");
    }

    @Test
    void aNameOfTheSequenceWithoutAnEntryIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, missing]").withFallback(COMPLETE);

        assertThatThrownBy(() -> settings(config))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'startup-sequence' names 'missing', which is no entry of 'processes'");
    }

    @Test
    void aNameOfTheSequenceWhoseEntryIsSetToNullIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [removed]").withFallback(COMPLETE);

        assertThatThrownBy(() -> settings(config))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'startup-sequence' names 'removed', which is no entry of 'processes'");
    }

    @Test
    void aProcessThatRequiresOneAfterItIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, http, pipeline]").withFallback(COMPLETE);

        assertThatThrownBy(() -> settings(config))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'startup-sequence' must name 'pipeline' before 'http', which requires it");
    }

    @Test
    void aProcessThatRequiresOneOutsideTheSequenceIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, http]").withFallback(COMPLETE);

        assertThatThrownBy(() -> settings(config))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'startup-sequence' must name 'pipeline' before 'http', which requires it");
    }

    @Test
    void aProcessThatRequiresAnUndefinedOneIsRejected() {
        Config config = ConfigFactory.parseString("processes.http.require.service-manager = nowhere").withFallback(COMPLETE);

        assertThatThrownBy(() -> settings(config))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'startup-sequence' must name 'nowhere' before 'http', which requires it");
    }

    @Test
    void aProcessOutsideTheSequenceIsReadAndItsRequiresAreNotChecked() {
        Config config = ConfigFactory.parseString("processes.unused.require.x = nowhere").withFallback(COMPLETE);

        assertThat(settings(config).startupSequence).extracting(ProcessDefinition::name).containsExactly("broker", "pipeline", "http");
    }
}
