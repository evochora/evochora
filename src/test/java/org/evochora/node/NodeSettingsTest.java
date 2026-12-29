package org.evochora.node;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that the {@link Node} reads the block {@code node} completely and strictly: the startup
 * sequence, every entry of {@code processes} with its keys, and the rules that tie the sequence to the
 * entries.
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

    @Test
    void anEmptySequenceStartsNothing() {
        assertThatCode(() -> new Node(ConfigFactory.parseString("startup-sequence = []").withFallback(COMPLETE)))
            .as("no class the processes name exists, so that none can be built").doesNotThrowAnyException();
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Node: setting 'startup-sequence' is missing")
    void theSequenceIsRequired() {
        assertThatThrownBy(() -> new Node(COMPLETE.withoutPath("startup-sequence")))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'startup-sequence' is missing");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Node: setting 'processes' is missing")
    void theProcessesAreRequired() {
        assertThatThrownBy(() -> new Node(COMPLETE.withoutPath("processes")))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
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
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Process 'unused': setting 'class-name' is missing")
    void theClassNameOfAProcessIsRequired() {
        assertThatThrownBy(() -> new Node(COMPLETE.withoutPath("processes.unused.class-name")))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Process 'unused': setting 'class-name' is missing");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Process 'pipeline': setting 'class-name' is missing")
    void theClassOfAProcessIsRequired() {
        assertThatThrownBy(() -> new Node(COMPLETE.withoutPath("processes.pipeline.class-name")))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Process 'pipeline': setting 'class-name' is missing");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Process 'broker': unknown setting 'enabled'.*")
    void anUnknownSettingOfAProcessIsRejected() {
        Config config = ConfigFactory.parseString("processes.broker.enabled = true").withFallback(COMPLETE);

        assertThatThrownBy(() -> new Node(config))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("Process 'broker': unknown setting 'enabled'")
            .hasMessageEndingWith("Known settings: class-name, require, settings");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Process 'broker': the entry must be a block, but was 1")
    void aProcessThatIsNoBlockIsRejected() {
        Config config = ConfigFactory.parseString("processes.broker = 1").withFallback(COMPLETE);

        assertThatThrownBy(() -> new Node(config))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Process 'broker': the entry must be a block, but was 1");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR,
        messagePattern = "Process 'http': setting 'require' must be a block of named entries, but was \"pipeline\"")
    void aRequireThatIsNoBlockIsRejected() {
        Config config = ConfigFactory.parseString("processes.http.require = \"pipeline\"").withFallback(COMPLETE);

        assertThatThrownBy(() -> new Node(config))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Process 'http': setting 'require' must be a block of named entries, "
                + "but was \"pipeline\"");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR,
        messagePattern = "Process 'http': setting 'require\\.service-manager' must be a string, but was a list")
    void aRequiredNameThatIsNoStringIsRejected() {
        Config config = ConfigFactory.parseString("processes.http.require.service-manager = [pipeline]")
            .withFallback(COMPLETE);

        assertThatThrownBy(() -> new Node(config))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Process 'http': setting 'require.service-manager' must be a string, but was a list");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR, messagePattern = "Node: setting 'startup-sequence' names 'broker' twice")
    void aNameTwiceInTheSequenceIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, pipeline, broker]").withFallback(COMPLETE);

        assertThatThrownBy(() -> new Node(config))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'startup-sequence' names 'broker' twice");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR,
        messagePattern = "Node: setting 'startup-sequence' names 'missing', which is no entry of 'processes'")
    void aNameOfTheSequenceWithoutAnEntryIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, missing]").withFallback(COMPLETE);

        assertThatThrownBy(() -> new Node(config))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'startup-sequence' names 'missing', which is no entry of 'processes'");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR,
        messagePattern = "Node: setting 'startup-sequence' names 'removed', which is no entry of 'processes'")
    void aNameOfTheSequenceWhoseEntryIsSetToNullIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [removed]").withFallback(COMPLETE);

        assertThatThrownBy(() -> new Node(config))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'startup-sequence' names 'removed', which is no entry of 'processes'");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR,
        messagePattern = "Node: setting 'startup-sequence' must name 'pipeline' before 'http', which requires it")
    void aProcessThatRequiresOneAfterItIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, http, pipeline]").withFallback(COMPLETE);

        assertThatThrownBy(() -> new Node(config))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'startup-sequence' must name 'pipeline' before 'http', which requires it");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR,
        messagePattern = "Node: setting 'startup-sequence' must name 'pipeline' before 'http', which requires it")
    void aProcessThatRequiresOneOutsideTheSequenceIsRejected() {
        Config config = ConfigFactory.parseString("startup-sequence = [broker, http]").withFallback(COMPLETE);

        assertThatThrownBy(() -> new Node(config))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'startup-sequence' must name 'pipeline' before 'http', which requires it");
    }

    @Test
    @ExpectLog(level = LogLevel.ERROR,
        messagePattern = "Node: setting 'startup-sequence' must name 'nowhere' before 'http', which requires it")
    void aProcessThatRequiresAnUndefinedOneIsRejected() {
        Config config = ConfigFactory.parseString("processes.http.require.service-manager = nowhere").withFallback(COMPLETE);

        assertThatThrownBy(() -> new Node(config))
            .isInstanceOf(NodeStartException.class)
            .cause().isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("Node: setting 'startup-sequence' must name 'nowhere' before 'http', which requires it");
    }

    @Test
    void aProcessOutsideTheSequenceIsReadAndItsRequiresAreNotChecked() {
        Config config = ConfigFactory.parseString("startup-sequence = [], processes.unused.require.x = nowhere")
            .withFallback(COMPLETE);

        assertThatCode(() -> new Node(config)).doesNotThrowAnyException();
    }
}
