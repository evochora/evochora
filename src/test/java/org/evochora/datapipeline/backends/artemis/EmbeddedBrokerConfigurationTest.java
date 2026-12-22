package org.evochora.datapipeline.backends.artemis;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.activemq.artemis.core.config.Configuration;
import org.apache.activemq.artemis.core.settings.impl.AddressSettings;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests what {@link EmbeddedBrokerConfiguration} makes of a broker's settings: the settings
 * Artemis is started with. No broker runs in these tests.
 */
@Tag("unit")
class EmbeddedBrokerConfigurationTest {

    private static final Config SETTINGS = ConfigFactory.parseString("""
        server-id = 4
        username = "tester"
        password = "secret"
        network {
            enabled = false
        }
        data-directory = "/tmp/evochora-broker-configuration-test"
        data-directory-lock-timeout-ms = 5000
        persistence-enabled = true
        force-writes-to-disk = true
        journal-retention {
            enabled = false
        }
        max-disk-usage = -1
        """);

    private static Configuration configurationWith(String overrides) throws Exception {
        return EmbeddedBrokerConfiguration.of(
            EmbeddedBrokerSettings.fromConfig("Test broker", ConfigFactory.parseString(overrides).withFallback(SETTINGS)));
    }

    @Test
    @DisplayName("A broker that forces its writes to disk waits for the disk in every one of Artemis' four places")
    void aBrokerThatForcesItsWritesWaitsForTheDiskEverywhere() throws Exception {
        Configuration forcing = configurationWith("force-writes-to-disk = true");

        assertThat(forcing.isJournalSyncNonTransactional()).isTrue();
        assertThat(forcing.isJournalSyncTransactional()).isTrue();
        assertThat(forcing.isJournalDatasync()).isTrue();
        assertThat(forcing.isLargeMessageSync()).isTrue();
    }

    @Test
    @DisplayName("A broker that does not force its writes to disk waits for the disk in none of them")
    void aBrokerThatDoesNotForceItsWritesWaitsNowhere() throws Exception {
        Configuration notForcing = configurationWith("force-writes-to-disk = false");

        assertThat(notForcing.isJournalSyncNonTransactional()).isFalse();
        assertThat(notForcing.isJournalSyncTransactional()).isFalse();
        assertThat(notForcing.isJournalDatasync()).isFalse();
        assertThat(notForcing.isLargeMessageSync()).isFalse();
    }

    @Test
    @DisplayName("A broker waits for the lock on its data directory as long as its settings say")
    void aBrokerWaitsForTheLockOnItsDataDirectoryAsLongAsItsSettingsSay() throws Exception {
        assertThat(configurationWith("data-directory-lock-timeout-ms = 1234").getJournalLockAcquisitionTimeout())
            .isEqualTo(1234);
    }

    @Test
    @DisplayName("Only a broker with journal retention gets a retention directory")
    void onlyABrokerWithJournalRetentionGetsARetentionDirectory() throws Exception {
        Configuration retaining = configurationWith("""
            journal-retention {
                enabled = true
                directory = "/tmp/evochora-broker-configuration-test/history"
                period-days = 0
                max-bytes = 0
            }
            """);

        assertThat(retaining.getJournalRetentionDirectory()).isNotNull();
        assertThat(configurationWith("").getJournalRetentionDirectory()).isNull();
    }

    @Test
    @DisplayName("The broker gives no message up at any address, and leaves the other rules to whoever owns the address")
    void everyAddressNeverGivesAMessageUp() throws Exception {
        AddressSettings settings = configurationWith("").getAddressSettings().get("#");

        assertThat(settings.getMaxDeliveryAttempts()).describedAs("0 stands for no limit").isZero();
        assertThat(settings).describedAs("nothing else is set")
            .isEqualTo(new AddressSettings().setMaxDeliveryAttempts(0));
    }

    @Test
    @DisplayName("A broker accepts connections from its own process, and from the network only when asked to")
    void aBrokerAcceptsNetworkConnectionsOnlyWhenAskedTo() throws Exception {
        Configuration networked = configurationWith("""
            network {
                enabled = true
                host = "127.0.0.1"
                port = 61699
            }
            """);

        assertThat(configurationWith("").getAcceptorConfigurations()).hasSize(1);
        assertThat(networked.getAcceptorConfigurations()).hasSize(2);
    }

    @Test
    @DisplayName("A broker given an IPv6 address keeps both the address and the port")
    void aBrokerGivenAnIpv6AddressKeepsBothTheAddressAndThePort() throws Exception {
        Configuration networked = configurationWith("""
            network {
                enabled = true
                host = "::1"
                port = 61699
            }
            """);

        assertThat(networked.getAcceptorConfigurations())
            .filteredOn(acceptor -> "network".equals(acceptor.getName()))
            .singleElement()
            .satisfies(acceptor -> {
                // In brackets, as a URI writes it; Java reads that form as the address
                assertThat(String.valueOf(acceptor.getParams().get("host"))).isEqualTo("[::1]");
                assertThat(String.valueOf(acceptor.getParams().get("port"))).isEqualTo("61699");
            });
    }

    @Test
    @DisplayName("A broker accepts only connections that log in")
    void aBrokerAcceptsOnlyConnectionsThatLogIn() throws Exception {
        assertThat(configurationWith("").isSecurityEnabled()).isTrue();
    }
}
