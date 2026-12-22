package org.evochora.node.processes.h2;

import java.net.BindException;
import java.sql.SQLException;

import org.evochora.util.CauseChain;
import org.h2.api.ErrorCode;
import org.h2.engine.SysProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Makes the H2 servers of a node listen where the setting {@code database.reachable-from-network}
 * of each of them says.
 * <p>
 * Left to itself, H2 opens the port of a server on every network address of the computer and
 * turns a connection from another computer away only once it is made. A port that is open to the
 * network makes a firewall ask the user whether the program may be reached, although nothing can
 * be. So where the database is not to be reached from other computers, H2 is told to listen on
 * this computer alone.
 * <p>
 * H2 takes this from the system property {@code h2.bindAddress}, which it reads once, with its
 * first use, and which holds for all its servers together. That is why the setting is one for the
 * database and not one for each server, and why a server applies it before it opens its port. The
 * servers are the first to use H2 in a node whose configuration gives them no dependency; where
 * something used H2 before them, the property comes too late, and the server reports it. A
 * property given at the start of the JVM is left as it is.
 * <p>
 * It also finds, in a failure of a server's start, the failure to open the server's port, so that
 * the server can report that cause with the reason the operating system gave.
 */
final class H2ServerNetwork {

    static final String PROPERTY = "h2.bindAddress";
    static final String THIS_COMPUTER = "localhost";

    private static final Logger LOGGER = LoggerFactory.getLogger(H2ServerNetwork.class);

    private H2ServerNetwork() {
    }

    /**
     * Makes H2 listen where a server needs it, before the server opens its port.
     *
     * @param server               the name of the server, for the messages
     * @param reachableFromNetwork whether the database of the server may be reached from other
     *                             computers
     * @param allowsOthers         whether the server's own setting lets other computers connect
     */
    static void apply(final String server, final boolean reachableFromNetwork, final boolean allowsOthers) {
        if (reachableFromNetwork) {
            return;
        }
        restrictToThisComputer();
        if (SysProperties.BIND_ADDRESS == null) {
            LOGGER.warn("H2 was in use before the {} started and had read its listening address: the {} listens "
                    + "on every network address, although its database is not to be reached from the network.",
                    server, server);
        } else if (allowsOthers) {
            LOGGER.warn("The {} is set to allow connections from other computers, but its database is not to be "
                    + "reached from the network: it listens on this computer only.", server);
        }
    }

    /** Names this computer as the address H2 listens on, unless an address is named already. */
    static void restrictToThisComputer() {
        if (System.getProperty(PROPERTY) == null) {
            System.setProperty(PROPERTY, THIS_COMPUTER);
        }
    }

    /**
     * Returns the failure to open a server's port behind a failure of the server's start: H2
     * reports a port it cannot open with its error code for that, and carries the failure of the
     * bind in its cause chain.
     *
     * @param e the failure H2 reported for the start of a server
     * @return the failure of the bind, whose message gives the reason, or {@code null} if H2 did not
     *         report a port it could not open, or reported it without a failure of the bind
     */
    static BindException portFailureOf(final SQLException e) {
        if (e.getErrorCode() != ErrorCode.EXCEPTION_OPENING_PORT_2) {
            return null;
        }
        return CauseChain.find(e, BindException.class);
    }
}
