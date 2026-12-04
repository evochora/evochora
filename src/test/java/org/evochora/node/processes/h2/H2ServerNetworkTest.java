package org.evochora.node.processes.h2;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Which address the H2 servers of a node name to H2 as the one to listen on.
 */
@Tag("unit")
class H2ServerNetworkTest {

    private String before;

    @BeforeEach
    void remember() {
        before = System.getProperty(H2ServerNetwork.PROPERTY);
        System.clearProperty(H2ServerNetwork.PROPERTY);
    }

    @AfterEach
    void restore() {
        if (before == null) {
            System.clearProperty(H2ServerNetwork.PROPERTY);
        } else {
            System.setProperty(H2ServerNetwork.PROPERTY, before);
        }
    }

    @Test
    void restrictingNamesThisComputerAsTheAddressH2ListensOn() {
        H2ServerNetwork.restrictToThisComputer();

        assertThat(System.getProperty(H2ServerNetwork.PROPERTY)).isEqualTo(H2ServerNetwork.THIS_COMPUTER);
    }

    @Test
    void anAddressGivenAtTheStartOfTheJvmIsLeftAsItIs() {
        System.setProperty(H2ServerNetwork.PROPERTY, "192.0.2.1");

        H2ServerNetwork.restrictToThisComputer();

        assertThat(System.getProperty(H2ServerNetwork.PROPERTY)).isEqualTo("192.0.2.1");
    }
}
