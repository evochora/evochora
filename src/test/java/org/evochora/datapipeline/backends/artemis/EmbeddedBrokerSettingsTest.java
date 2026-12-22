package org.evochora.datapipeline.backends.artemis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
    private static final String OWNER = "process 'test-broker'";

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
        data-directory-lock-timeout-ms = 2500
        force-writes-to-disk = true
        max-disk-usage = 90
        journal-retention {
            enabled = true
            directory = "/data/topic/history"
            period-days = 7
            max-bytes = 5000000000
        }
        """);

    @Test
    void readsEverySetting() {
        EmbeddedBrokerSettings settings = EmbeddedBrokerSettings.fromConfig(OWNER, COMPLETE);

        assertThat(settings.serverId()).isEqualTo(4);
        assertThat(settings.persistenceEnabled()).isTrue();
        assertThat(settings.dataDirectory()).isEqualTo("/data/topic");
        assertThat(settings.dataDirectoryLockTimeoutMs()).isEqualTo(2500);
        assertThat(settings.forceWritesToDisk()).isTrue();
        assertThat(settings.maxDiskUsage()).isEqualTo(90);
        assertThat(settings.journalRetention())
            .isEqualTo(new EmbeddedBrokerSettings.JournalRetention("/data/topic/history", 7, 5_000_000_000L));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "username", "password", "network.enabled", "network.host", "network.port",
        "persistence-enabled", "data-directory", "data-directory-lock-timeout-ms", "force-writes-to-disk",
        "max-disk-usage",
        "journal-retention.enabled", "journal-retention.directory", "journal-retention.period-days",
        "journal-retention.max-bytes"})
    void aMissingSettingFailsNamingTheBrokerAndTheSetting(String setting) {
        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(OWNER, COMPLETE.withoutPath(setting)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting '" + setting + "' is missing");
    }

    @Test
    void aMissingServerIdFailsNamingIt() {
        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(OWNER, COMPLETE.withoutPath("server-id")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'server-id' is missing");
    }

    @Test
    void aBrokerThatAcceptsNoNetworkConnectionsNeedsNeitherHostNorPort() {
        EmbeddedBrokerSettings settings = EmbeddedBrokerSettings.fromConfig(OWNER, 
            ConfigFactory.parseString("network { enabled = false }").withFallback(COMPLETE.withoutPath("network")));

        assertThat(settings.network()).isNull();
    }

    @Test
    void aBrokerThatAcceptsNetworkConnectionsHasToForceItsWritesToDisk() {
        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(OWNER, 
                ConfigFactory.parseString("force-writes-to-disk = false, journal-retention.enabled = false")
                    .withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("network.enabled=true requires force-writes-to-disk=true")
            .hasMessageContaining("server-id=4");
    }

    @Test
    void aBrokerThatAcceptsNetworkConnectionsHasToBePersistent() {
        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(OWNER, 
                ConfigFactory.parseString("persistence-enabled = false, journal-retention.enabled = false")
                    .withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("network.enabled=true requires persistence-enabled=true")
            .hasMessageContaining("server-id=4");
    }

    @Test
    void theNetworkBlockNamesTheInterfaceAndThePort() {
        EmbeddedBrokerSettings settings = EmbeddedBrokerSettings.fromConfig(OWNER, COMPLETE);

        assertThat(settings.username()).isEqualTo("tester");
        assertThat(settings.password()).isEqualTo("secret");
        assertThat(settings.network()).isEqualTo(new EmbeddedBrokerSettings.Network("127.0.0.1", 61699));
    }

    @Test
    void aBrokerWithoutJournalRetentionNeedsNoneOfItsSettings() {
        Config withoutRetention = COMPLETE.withoutPath("journal-retention")
            .withFallback(ConfigFactory.parseString("journal-retention { enabled = false }"));

        assertThat(EmbeddedBrokerSettings.fromConfig(OWNER, withoutRetention).journalRetention()).isNull();
    }

    @Test
    void aBrokerWithoutJournalRetentionAndWithoutNetworkNeedNotForceItsWritesToDisk() {
        Config notForcing = COMPLETE.withoutPath("journal-retention").withoutPath("network")
            .withFallback(ConfigFactory.parseString("journal-retention { enabled = false }, network { enabled = false }"))
            .withValue("force-writes-to-disk", ConfigFactory.parseString("v = false").getValue("v"));

        assertThat(EmbeddedBrokerSettings.fromConfig(OWNER, notForcing).forceWritesToDisk()).isFalse();
    }

    @Test
    void journalRetentionIsRejectedForABrokerThatDoesNotForceItsWritesToDisk() {
        Config contradictory = COMPLETE
            .withValue("force-writes-to-disk", ConfigFactory.parseString("v = false").getValue("v"));

        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(OWNER, contradictory))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("journal-retention.enabled=true requires force-writes-to-disk=true")
            .hasMessageContaining("server-id=4");
    }

    @Test
    void aBrokerWithoutPersistenceNeedsNoDataDirectoryAndForcesNothing() {
        Config inMemory = COMPLETE.withoutPath("data-directory").withoutPath("data-directory-lock-timeout-ms")
            .withoutPath("force-writes-to-disk").withoutPath("journal-retention").withoutPath("network")
            .withFallback(ConfigFactory.parseString("journal-retention { enabled = false }, network { enabled = false }"))
            .withValue("persistence-enabled", ConfigFactory.parseString("v = false").getValue("v"));

        EmbeddedBrokerSettings settings = EmbeddedBrokerSettings.fromConfig(OWNER, inMemory);

        assertThat(settings.persistenceEnabled()).isFalse();
        assertThat(settings.dataDirectory()).isNull();
        assertThat(settings.dataDirectoryLockTimeoutMs()).isZero();
        assertThat(settings.forceWritesToDisk()).isFalse();
    }

    /** A wait of 0 milliseconds would fail every start, since taking the lock takes time as well. */
    @Test
    void aWaitForTheDataDirectoryBelowOneMillisecondIsRejected() {
        Config noWait = COMPLETE
            .withValue("data-directory-lock-timeout-ms", ConfigFactory.parseString("v = 0").getValue("v"));

        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(OWNER, noWait))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'data-directory-lock-timeout-ms' must be at least 1, but was 0");
    }

    @Test
    void journalRetentionIsRejectedForABrokerWithoutPersistence() {
        Config contradictory = COMPLETE
            .withValue("persistence-enabled", ConfigFactory.parseString("v = false").getValue("v"));

        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(OWNER, contradictory))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("journal-retention.enabled=true requires persistence-enabled=true")
            .hasMessageContaining("server-id=4");
    }

    @Test
    void anUnknownSettingFailsNamingIt() {
        Config unknown = ConfigFactory.parseString("persistenceEnabled = true").withFallback(COMPLETE);

        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(OWNER, unknown))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'persistenceEnabled' (");
    }

    @Test
    void anUnknownSettingOfANestedBlockFailsNamingItByItsPath() {
        Config unknown = ConfigFactory.parseString("journal-retention.periodDays = 7").withFallback(COMPLETE);

        assertThatThrownBy(() -> EmbeddedBrokerSettings.fromConfig(OWNER, unknown))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'journal-retention.periodDays' (");
    }
}
