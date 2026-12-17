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
 * The options of an embedded broker as {@link EmbeddedBrokerOptions#fromConfig(Config)} reads
 * them: every option is required, except those that only a persistent broker or only a broker
 * with journal retention uses, and journal retention is rejected for a broker without persistence
 * and for one that does not force its writes to disk.
 */
@Tag("unit")
class EmbeddedBrokerOptionsTest {

    /** The complete options of a persistent broker with journal retention. */
    private static final Config COMPLETE = ConfigFactory.parseString("""
        serverId = 4
        username = "tester"
        password = "secret"
        network {
            enabled = true
            host = "127.0.0.1"
            port = 61699
        }
        persistenceEnabled = true
        dataDirectory = "/data/topic"
        forceWritesToDisk = true
        maxDiskUsage = 90
        journalRetention {
            enabled = true
            directory = "/data/topic/history"
            periodDays = 7
            maxBytes = 5000000000
        }
        addressSettings {
            redeliveryDelayMs = 5000
            redeliveryMultiplier = 2.0
            maxRedeliveryDelayMs = 300000
            maxSizeBytes = 20971520
            pageSizeBytes = 104857600
        }
        """);

    @Test
    void readsEveryOption() {
        EmbeddedBrokerOptions options = EmbeddedBrokerOptions.fromConfig(COMPLETE);

        assertThat(options.serverId()).isEqualTo(4);
        assertThat(options.persistenceEnabled()).isTrue();
        assertThat(options.dataDirectory()).isEqualTo("/data/topic");
        assertThat(options.forceWritesToDisk()).isTrue();
        assertThat(options.maxDiskUsage()).isEqualTo(90);
        assertThat(options.journalRetention())
            .isEqualTo(new EmbeddedBrokerOptions.JournalRetention("/data/topic/history", 7, 5_000_000_000L));
        assertThat(options.addressSettings())
            .isEqualTo(new EmbeddedBrokerOptions.AddressSettings(5000, 2.0, 300000, 20971520, 104857600));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "username", "password", "network.enabled", "network.host", "network.port",
        "persistenceEnabled", "dataDirectory", "forceWritesToDisk", "maxDiskUsage",
        "journalRetention.enabled", "journalRetention.directory", "journalRetention.periodDays",
        "journalRetention.maxBytes",
        "addressSettings.redeliveryDelayMs", "addressSettings.redeliveryMultiplier",
        "addressSettings.maxRedeliveryDelayMs",
        "addressSettings.maxSizeBytes", "addressSettings.pageSizeBytes"})
    void aMissingOptionFailsNamingTheBrokerAndTheOption(String option) {
        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(COMPLETE.withoutPath(option)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Embedded broker (serverId=4): setting '" + option + "' is missing");
    }

    @Test
    void aMissingServerIdFailsNamingIt() {
        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(COMPLETE.withoutPath("serverId")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Embedded broker: setting 'serverId' is missing");
    }

    @Test
    void aBrokerThatAcceptsNoNetworkConnectionsNeedsNeitherHostNorPort() {
        EmbeddedBrokerOptions options = EmbeddedBrokerOptions.fromConfig(
            ConfigFactory.parseString("network { enabled = false }").withFallback(COMPLETE.withoutPath("network")));

        assertThat(options.network()).isNull();
    }

    @Test
    void aBrokerThatAcceptsNetworkConnectionsHasToForceItsWritesToDisk() {
        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(
                ConfigFactory.parseString("forceWritesToDisk = false, journalRetention.enabled = false")
                    .withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("network.enabled=true requires forceWritesToDisk=true")
            .hasMessageContaining("serverId=4");
    }

    @Test
    void aBrokerThatAcceptsNetworkConnectionsHasToBePersistent() {
        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(
                ConfigFactory.parseString("persistenceEnabled = false, journalRetention.enabled = false")
                    .withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("network.enabled=true requires persistenceEnabled=true")
            .hasMessageContaining("serverId=4");
    }

    @Test
    void theNetworkBlockNamesTheInterfaceAndThePort() {
        EmbeddedBrokerOptions options = EmbeddedBrokerOptions.fromConfig(COMPLETE);

        assertThat(options.username()).isEqualTo("tester");
        assertThat(options.password()).isEqualTo("secret");
        assertThat(options.network()).isEqualTo(new EmbeddedBrokerOptions.Network("127.0.0.1", 61699));
    }

    @Test
    void aBrokerWithoutJournalRetentionNeedsNoneOfItsOptions() {
        Config withoutRetention = COMPLETE.withoutPath("journalRetention")
            .withFallback(ConfigFactory.parseString("journalRetention { enabled = false }"));

        assertThat(EmbeddedBrokerOptions.fromConfig(withoutRetention).journalRetention()).isNull();
    }

    @Test
    void aBrokerWithoutJournalRetentionAndWithoutNetworkNeedNotForceItsWritesToDisk() {
        Config notForcing = COMPLETE.withoutPath("journalRetention").withoutPath("network")
            .withFallback(ConfigFactory.parseString("journalRetention { enabled = false }, network { enabled = false }"))
            .withValue("forceWritesToDisk", ConfigFactory.parseString("v = false").getValue("v"));

        assertThat(EmbeddedBrokerOptions.fromConfig(notForcing).forceWritesToDisk()).isFalse();
    }

    /** An address without a limit, which Artemis takes -1 for, could hold any amount of memory. */
    @Test
    void anAddressWithoutALimitIsRejected() {
        Config unlimited = COMPLETE
            .withValue("addressSettings.maxSizeBytes", ConfigFactory.parseString("v = -1").getValue("v"));

        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(unlimited))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("addressSettings.maxSizeBytes must be at least 1")
            .hasMessageContaining("serverId=4");
    }

    @Test
    void journalRetentionIsRejectedForABrokerThatDoesNotForceItsWritesToDisk() {
        Config contradictory = COMPLETE
            .withValue("forceWritesToDisk", ConfigFactory.parseString("v = false").getValue("v"));

        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(contradictory))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("journalRetention.enabled=true requires forceWritesToDisk=true")
            .hasMessageContaining("serverId=4");
    }

    @Test
    void aBrokerWithoutPersistenceNeedsNoDataDirectoryAndForcesNothing() {
        Config inMemory = COMPLETE.withoutPath("dataDirectory").withoutPath("forceWritesToDisk")
            .withoutPath("journalRetention").withoutPath("network")
            .withFallback(ConfigFactory.parseString("journalRetention { enabled = false }, network { enabled = false }"))
            .withValue("persistenceEnabled", ConfigFactory.parseString("v = false").getValue("v"));

        EmbeddedBrokerOptions options = EmbeddedBrokerOptions.fromConfig(inMemory);

        assertThat(options.persistenceEnabled()).isFalse();
        assertThat(options.dataDirectory()).isNull();
        assertThat(options.forceWritesToDisk()).isFalse();
    }

    @Test
    void journalRetentionIsRejectedForABrokerWithoutPersistence() {
        Config contradictory = COMPLETE
            .withValue("persistenceEnabled", ConfigFactory.parseString("v = false").getValue("v"));

        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(contradictory))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("journalRetention.enabled=true requires persistenceEnabled=true")
            .hasMessageContaining("serverId=4");
    }
}
