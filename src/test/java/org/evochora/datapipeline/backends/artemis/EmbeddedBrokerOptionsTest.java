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
 * The options of an embedded broker as {@link EmbeddedBrokerOptions#fromConfig(String, Config)} reads
 * them: every option is required, except those that only a persistent broker or only a broker
 * with journal retention uses, and journal retention is rejected for a broker without persistence
 * and for one that does not force its writes to disk. A key the broker does not know is rejected,
 * in the block of the broker and in each of its nested blocks.
 */
@Tag("unit")
class EmbeddedBrokerOptionsTest {

    /** The owner the messages name. */
    private static final String OWNER = "process 'test-broker'";

    /** The complete options of a persistent broker with journal retention. */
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
        address-settings {
            redelivery-delay-ms = 5000
            redelivery-multiplier = 2.0
            max-redelivery-delay-ms = 300000
            max-size-bytes = 20971520
            page-size-bytes = 104857600
        }
        """);

    @Test
    void readsEveryOption() {
        EmbeddedBrokerOptions options = EmbeddedBrokerOptions.fromConfig(OWNER, COMPLETE);

        assertThat(options.serverId()).isEqualTo(4);
        assertThat(options.persistenceEnabled()).isTrue();
        assertThat(options.dataDirectory()).isEqualTo("/data/topic");
        assertThat(options.dataDirectoryLockTimeoutMs()).isEqualTo(2500);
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
        "persistence-enabled", "data-directory", "data-directory-lock-timeout-ms", "force-writes-to-disk",
        "max-disk-usage",
        "journal-retention.enabled", "journal-retention.directory", "journal-retention.period-days",
        "journal-retention.max-bytes",
        "address-settings.redelivery-delay-ms", "address-settings.redelivery-multiplier",
        "address-settings.max-redelivery-delay-ms",
        "address-settings.max-size-bytes", "address-settings.page-size-bytes"})
    void aMissingOptionFailsNamingTheBrokerAndTheOption(String option) {
        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(OWNER, COMPLETE.withoutPath(option)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting '" + option + "' is missing");
    }

    @Test
    void aMissingServerIdFailsNamingIt() {
        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(OWNER, COMPLETE.withoutPath("server-id")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'server-id' is missing");
    }

    @Test
    void aBrokerThatAcceptsNoNetworkConnectionsNeedsNeitherHostNorPort() {
        EmbeddedBrokerOptions options = EmbeddedBrokerOptions.fromConfig(OWNER, 
            ConfigFactory.parseString("network { enabled = false }").withFallback(COMPLETE.withoutPath("network")));

        assertThat(options.network()).isNull();
    }

    @Test
    void aBrokerThatAcceptsNetworkConnectionsHasToForceItsWritesToDisk() {
        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(OWNER, 
                ConfigFactory.parseString("force-writes-to-disk = false, journal-retention.enabled = false")
                    .withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("network.enabled=true requires force-writes-to-disk=true")
            .hasMessageContaining("server-id=4");
    }

    @Test
    void aBrokerThatAcceptsNetworkConnectionsHasToBePersistent() {
        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(OWNER, 
                ConfigFactory.parseString("persistence-enabled = false, journal-retention.enabled = false")
                    .withFallback(COMPLETE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("network.enabled=true requires persistence-enabled=true")
            .hasMessageContaining("server-id=4");
    }

    @Test
    void theNetworkBlockNamesTheInterfaceAndThePort() {
        EmbeddedBrokerOptions options = EmbeddedBrokerOptions.fromConfig(OWNER, COMPLETE);

        assertThat(options.username()).isEqualTo("tester");
        assertThat(options.password()).isEqualTo("secret");
        assertThat(options.network()).isEqualTo(new EmbeddedBrokerOptions.Network("127.0.0.1", 61699));
    }

    @Test
    void aBrokerWithoutJournalRetentionNeedsNoneOfItsOptions() {
        Config withoutRetention = COMPLETE.withoutPath("journal-retention")
            .withFallback(ConfigFactory.parseString("journal-retention { enabled = false }"));

        assertThat(EmbeddedBrokerOptions.fromConfig(OWNER, withoutRetention).journalRetention()).isNull();
    }

    @Test
    void aBrokerWithoutJournalRetentionAndWithoutNetworkNeedNotForceItsWritesToDisk() {
        Config notForcing = COMPLETE.withoutPath("journal-retention").withoutPath("network")
            .withFallback(ConfigFactory.parseString("journal-retention { enabled = false }, network { enabled = false }"))
            .withValue("force-writes-to-disk", ConfigFactory.parseString("v = false").getValue("v"));

        assertThat(EmbeddedBrokerOptions.fromConfig(OWNER, notForcing).forceWritesToDisk()).isFalse();
    }

    /** An address without a limit, which Artemis takes -1 for, could hold any amount of memory. */
    @Test
    void anAddressWithoutALimitIsRejected() {
        Config unlimited = COMPLETE
            .withValue("address-settings.max-size-bytes", ConfigFactory.parseString("v = -1").getValue("v"));

        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(OWNER, unlimited))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("address-settings.max-size-bytes must be at least 1")
            .hasMessageContaining("server-id=4");
    }

    @Test
    void journalRetentionIsRejectedForABrokerThatDoesNotForceItsWritesToDisk() {
        Config contradictory = COMPLETE
            .withValue("force-writes-to-disk", ConfigFactory.parseString("v = false").getValue("v"));

        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(OWNER, contradictory))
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

        EmbeddedBrokerOptions options = EmbeddedBrokerOptions.fromConfig(OWNER, inMemory);

        assertThat(options.persistenceEnabled()).isFalse();
        assertThat(options.dataDirectory()).isNull();
        assertThat(options.dataDirectoryLockTimeoutMs()).isZero();
        assertThat(options.forceWritesToDisk()).isFalse();
    }

    /** A wait of 0 milliseconds would fail every start, since taking the lock takes time as well. */
    @Test
    void aWaitForTheDataDirectoryBelowOneMillisecondIsRejected() {
        Config noWait = COMPLETE
            .withValue("data-directory-lock-timeout-ms", ConfigFactory.parseString("v = 0").getValue("v"));

        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(OWNER, noWait))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ": setting 'data-directory-lock-timeout-ms' must be at least 1, but was 0");
    }

    @Test
    void journalRetentionIsRejectedForABrokerWithoutPersistence() {
        Config contradictory = COMPLETE
            .withValue("persistence-enabled", ConfigFactory.parseString("v = false").getValue("v"));

        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(OWNER, contradictory))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("journal-retention.enabled=true requires persistence-enabled=true")
            .hasMessageContaining("server-id=4");
    }

    @Test
    void anUnknownOptionFailsNamingIt() {
        Config unknown = ConfigFactory.parseString("persistenceEnabled = true").withFallback(COMPLETE);

        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(OWNER, unknown))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'persistenceEnabled' (");
    }

    @Test
    void anUnknownOptionOfANestedBlockFailsNamingItByItsPath() {
        Config unknown = ConfigFactory.parseString("journal-retention.periodDays = 7").withFallback(COMPLETE);

        assertThatThrownBy(() -> EmbeddedBrokerOptions.fromConfig(OWNER, unknown))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ": unknown setting 'journal-retention.periodDays' (");
    }
}
