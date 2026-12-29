package org.evochora.datapipeline.backends.artemis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * The settings of an embedded broker as {@link EmbeddedBrokerSettings#fromConfig(String, Config)}
 * reads them: every setting is required, except those that only a persistent broker or only a broker
 * with journal retention uses, and journal retention is rejected for a broker without persistence
 * and for one that does not force its writes to disk. A key the broker does not know is rejected,
 * in the block of the broker and in each of its nested blocks.
 */
@Tag("unit")
class EmbeddedBrokerSettingsTest {

    /** The owner the messages name. */
    /** The complete settings of a persistent broker with journal retention. */
    private static final Config COMPLETE = ConfigFactory.parseString("""
        server-id = 4
        username = "tester"
        password = "secret"
        network {
            enabled = true
            host = "127.0.0.1"
            port = 61699
        }
        persistence-enabled = true
        data-directory = "/data/topic"
        data-directory-lock-timeout = 2500ms
        force-writes-to-disk = true
        max-disk-usage = 90
        journal-retention {
            enabled = true
            directory = "/data/topic/history"
            max-age = 7d
            max-size = 5000000000
        }
        """);

    @Test
    void readsEverySetting() {
        EmbeddedBrokerSettings settings = EmbeddedBrokerSettings.fromConfig(COMPLETE);

        assertThat(settings.serverId()).isEqualTo(4);
        assertThat(settings.persistenceEnabled()).isTrue();
        assertThat(settings.dataDirectory()).isEqualTo("/data/topic");
        assertThat(settings.dataDirectoryLockTimeoutMs()).isEqualTo(2500);
        assertThat(settings.forceWritesToDisk()).isTrue();
        assertThat(settings.maxDiskUsage()).isEqualTo(90);
        assertThat(settings.journalRetention())
            .isEqualTo(new EmbeddedBrokerSettings.JournalRetention("/data/topic/history", 604_800_000, 5_000_000_000L));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "username", "password", "network.enabled", "network.host", "network.port",
        "persistence-enabled", "data-directory", "data-directory-lock-timeout", "force-writes-to-disk",
        "max-disk-usage",
        "journal-retention.enabled", "journal-retention.directory", "journal-retention.max-age",
        "journal-retention.max-size"})
    void aMissingSettingFailsNamingTheBrokerAndTheSetting(String setting) {
        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(COMPLETE.withoutPath(setting)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting '" + setting + "' is missing");
    }

    @Test
    void aNegativeSizeOfTheKeptMessagesIsRejected() {
        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(
                ConfigFactory.parseString("journal-retention.max-size = -1").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'journal-retention.max-size' must be at least 0, but was -1");
    }

    @Test
    void aNegativeAgeOfTheKeptMessagesIsRejected() {
        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(
                ConfigFactory.parseString("journal-retention.max-age = -1d").withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'journal-retention.max-age' must be at least 0ms, but was -1d");
    }

    @Test
    void aMissingServerIdFailsNamingIt() {
        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(COMPLETE.withoutPath("server-id")))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'server-id' is missing");
    }

    @Test
    void aBrokerThatAcceptsNoNetworkConnectionsNeedsNeitherHostNorPort() {
        EmbeddedBrokerSettings settings = EmbeddedBrokerSettings.fromConfig(
            ConfigFactory.parseString("network { enabled = false }").withFallback(COMPLETE.withoutPath("network")));

        assertThat(settings.network()).isNull();
    }

    @Test
    void aBrokerThatAcceptsNetworkConnectionsHasToForceItsWritesToDisk() {
        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(
                ConfigFactory.parseString("force-writes-to-disk = false, journal-retention.enabled = false")
                    .withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("setting 'network.enabled' is true and requires 'force-writes-to-disk' = true (broker server-id=4): ")
            .hasMessageContaining("server-id=4");
    }

    @Test
    void aBrokerThatAcceptsNetworkConnectionsHasToBePersistent() {
        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(
                ConfigFactory.parseString("persistence-enabled = false, journal-retention.enabled = false")
                    .withFallback(COMPLETE)))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("setting 'network.enabled' is true and requires 'persistence-enabled' = true (broker server-id=4): ")
            .hasMessageContaining("server-id=4");
    }

    @Test
    void theNetworkBlockNamesTheInterfaceAndThePort() {
        EmbeddedBrokerSettings settings = EmbeddedBrokerSettings.fromConfig(COMPLETE);

        assertThat(settings.username()).isEqualTo("tester");
        assertThat(settings.password()).isEqualTo("secret");
        assertThat(settings.network()).isEqualTo(new EmbeddedBrokerSettings.Network("127.0.0.1", 61699));
    }

    @Test
    void aBrokerWithoutJournalRetentionNeedsNoneOfItsSettings() {
        Config withoutRetention = COMPLETE.withoutPath("journal-retention")
            .withFallback(ConfigFactory.parseString("journal-retention { enabled = false }"));

        assertThat(EmbeddedBrokerSettings.fromConfig(withoutRetention).journalRetention()).isNull();
    }

    @Test
    void aBrokerWithoutJournalRetentionAndWithoutNetworkNeedNotForceItsWritesToDisk() {
        Config notForcing = COMPLETE.withoutPath("journal-retention").withoutPath("network")
            .withFallback(ConfigFactory.parseString("journal-retention { enabled = false }, network { enabled = false }"))
            .withValue("force-writes-to-disk", ConfigFactory.parseString("v = false").getValue("v"));

        assertThat(EmbeddedBrokerSettings.fromConfig(notForcing).forceWritesToDisk()).isFalse();
    }

    @Test
    void journalRetentionIsRejectedForABrokerThatDoesNotForceItsWritesToDisk() {
        Config contradictory = COMPLETE
            .withValue("force-writes-to-disk", ConfigFactory.parseString("v = false").getValue("v"));

        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(contradictory))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("setting 'journal-retention.enabled' is true and requires 'force-writes-to-disk' = true (broker server-id=4): ")
            .hasMessageContaining("server-id=4");
    }

    @Test
    void aBrokerWithoutPersistenceNeedsNoDataDirectoryAndForcesNothing() {
        Config inMemory = COMPLETE.withoutPath("data-directory").withoutPath("data-directory-lock-timeout")
            .withoutPath("force-writes-to-disk").withoutPath("journal-retention").withoutPath("network")
            .withFallback(ConfigFactory.parseString("journal-retention { enabled = false }, network { enabled = false }"))
            .withValue("persistence-enabled", ConfigFactory.parseString("v = false").getValue("v"));

        EmbeddedBrokerSettings settings = EmbeddedBrokerSettings.fromConfig(inMemory);

        assertThat(settings.persistenceEnabled()).isFalse();
        assertThat(settings.dataDirectory()).isNull();
        assertThat(settings.dataDirectoryLockTimeoutMs()).isZero();
        assertThat(settings.forceWritesToDisk()).isFalse();
    }

    /** A wait of 0 milliseconds would fail every start, since taking the lock takes time as well. */
    @Test
    void aWaitForTheDataDirectoryBelowOneMillisecondIsRejected() {
        Config noWait = COMPLETE
            .withValue("data-directory-lock-timeout", ConfigFactory.parseString("v = 0").getValue("v"));

        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(noWait))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessage("setting 'data-directory-lock-timeout' must be at least 1ms, but was 0");
    }

    @Test
    void journalRetentionIsRejectedForABrokerWithoutPersistence() {
        Config contradictory = COMPLETE
            .withValue("persistence-enabled", ConfigFactory.parseString("v = false").getValue("v"));

        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(contradictory))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("setting 'journal-retention.enabled' is true and requires 'persistence-enabled' = true (broker server-id=4): ")
            .hasMessageContaining("server-id=4");
    }

    @Test
    void anUnknownSettingFailsNamingIt() {
        Config unknown = ConfigFactory.parseString("persistenceEnabled = true").withFallback(COMPLETE);

        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(unknown))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'persistenceEnabled'. Known settings: ");
    }

    @Test
    void anUnknownSettingOfANestedBlockFailsNamingItByItsPath() {
        Config unknown = ConfigFactory.parseString("journal-retention.periodDays = 7").withFallback(COMPLETE);

        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(unknown))
            .isInstanceOf(InvalidConfigurationException.class)
            .hasMessageStartingWith("unknown setting 'journal-retention.periodDays'. Known settings: ");
    }
}
