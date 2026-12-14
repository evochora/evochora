package org.evochora.datapipeline.resources.broker;

import java.util.Arrays;

import org.apache.activemq.artemis.api.core.QueueConfiguration;
import org.apache.activemq.artemis.api.core.management.ResourceNames;
import org.apache.activemq.artemis.api.jms.management.JMSManagementHelper;

import org.evochora.datapipeline.resources.Disturbance;

import jakarta.jms.Connection;
import jakarta.jms.DeliveryMode;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Session;
import jakarta.jms.TemporaryQueue;

/**
 * Asks an Artemis broker about its queues and addresses and has it change them, over a JMS
 * connection to that broker.
 * <p>
 * A queue or topic resource reaches its broker through a connection only, whether the broker runs
 * in the same process or on another machine. What it needs to know from the broker beyond sending
 * and receiving, such as how many messages a queue holds, it asks here: the request goes to the
 * broker's management address as a message, and the broker answers with a message.
 * <p>
 * <strong>Failure:</strong> a request the broker does not answer within the time limit, or that
 * cannot be sent, ends in a {@link BrokerManagementException}. The caller decides what that means
 * for its question; this class answers nothing on the broker's behalf.
 * <p>
 * <strong>A connection of its own:</strong> the requests go over a connection that belongs to
 * this object. It is given up the moment it loses the broker, so that no request waits for the
 * broker inside Artemis: a request made while the broker is away fails at once, and the next one
 * opens a new connection.
 * <p>
 * <strong>Thread Safety:</strong> safe for use by several threads; the requests are made one at a
 * time. A thread must not be interrupted while it waits for an answer.
 */
public final class BrokerManagement implements AutoCloseable {

    private static final String MANAGEMENT_ADDRESS = "activemq.management";
    /** The code with which the broker rejects a replay when it keeps no retention journal. */
    private static final String NO_RETENTION_CONFIGURED = "AMQ229239";

    private final BrokerConnections connections;
    private final Disturbance disturbance;
    private final long timeoutMs;
    private Connection connection;
    private Session session;
    private MessageProducer requests;
    private TemporaryQueue replyQueue;
    private MessageConsumer replies;

    /**
     * Creates the management access to a broker and opens its connection.
     *
     * @param connections the connections to the broker, on which this object opens its own
     * @param disturbance where the loss of the broker is reported
     * @throws JMSException if the broker cannot be reached
     */
    public BrokerManagement(BrokerConnections connections, Disturbance disturbance) throws JMSException {
        this.connections = connections;
        this.disturbance = disturbance;
        this.timeoutMs = connections.callTimeoutMs();
        openConnectionIfNeeded();
    }

    /**
     * Opens the connection and the session for the requests, at the start and after the
     * connection was given up for having lost the broker.
     */
    private void openConnectionIfNeeded() throws JMSException {
        if (connection != null && connections.isGone(connection)) {
            closeConnection();
        }
        if (connection == null) {
            Connection opened = connections.open(disturbance);
            try {
                session = opened.createSession(false, Session.AUTO_ACKNOWLEDGE);
                requests = session.createProducer(session.createQueue(MANAGEMENT_ADDRESS));
                // A request is worth nothing after a broker restart, so the broker need not store it
                requests.setDeliveryMode(DeliveryMode.NON_PERSISTENT);
                connection = opened;
            } catch (JMSException | RuntimeException e) {
                release(opened);
                throw e;
            }
        }
    }

    private void closeConnection() {
        if (connection != null) {
            release(connection);
            connection = null;
            session = null;
            requests = null;
            replies = null;
            replyQueue = null;
        }
    }

    private void release(Connection released) {
        try {
            connections.release(released);
        } catch (JMSException | RuntimeException e) {
            // A connection that cannot be closed is dropped with the connections of the resource
        }
    }

    /**
     * How many messages a queue holds, those a consumer has taken and not yet acknowledged
     * included.
     *
     * @param queue the queue's name
     * @return the number of messages; 0 if the broker has no such queue
     * @throws BrokerManagementException if the broker cannot be asked
     */
    public synchronized long messageCount(String queue) {
        return queueExists(queue) ? queueNumber(queue, "messageCount") : 0;
    }

    /**
     * How many messages of a queue wait to be taken: those it holds, without the ones a consumer
     * has taken and not yet acknowledged and without the ones held back for a later redelivery.
     *
     * @param queue the queue's name
     * @return the number of waiting messages; 0 if the broker has no such queue
     * @throws BrokerManagementException if the broker cannot be asked
     */
    public synchronized long waitingMessageCount(String queue) {
        if (!queueExists(queue)) {
            return 0;
        }
        return Math.max(0, queueNumber(queue, "messageCount")
            - queueNumber(queue, "deliveringCount") - queueNumber(queue, "scheduledCount"));
    }

    /**
     * How many bytes the messages of an address take up in the broker, which is what the broker
     * compares with the address's size limit.
     *
     * @param address the address's name
     * @return the size in bytes; 0 if the broker has no such address
     * @throws BrokerManagementException if the broker cannot be asked
     */
    public synchronized long addressSize(String address) {
        if (!contains((Object[]) attribute(ResourceNames.BROKER, "addressNames"), address)) {
            return 0;
        }
        return ((Number) attribute(ResourceNames.ADDRESS + address, "addressSize")).longValue();
    }

    /**
     * Whether the broker has a queue of the given name.
     *
     * @param queue the queue's name
     * @return true if it exists
     * @throws BrokerManagementException if the broker cannot be asked
     */
    public synchronized boolean queueExists(String queue) {
        return contains((Object[]) attribute(ResourceNames.BROKER, "queueNames"), queue);
    }

    /**
     * Sets the rules the broker applies to an address, in place of those set for exactly this
     * address before. Rules set for a wider match still apply where these name nothing.
     *
     * @param address the address the rules are for
     * @param settingsJson the rules, as Artemis reads address settings from JSON
     * @throws BrokerManagementException if the broker rejects the rules or cannot be asked
     */
    public synchronized void setAddressSettings(String address, String settingsJson) {
        operation(ResourceNames.BROKER, "addAddressSettings", address, settingsJson);
    }

    /**
     * Creates a queue. Does nothing if the broker already has a queue of that name.
     *
     * @param queue the queue to create: its name, its address and its properties
     * @throws BrokerManagementException if the broker rejects the queue or cannot be asked
     */
    public synchronized void createQueue(QueueConfiguration queue) {
        operation(ResourceNames.BROKER, "createQueue", queue.toJSON(), true);
    }

    /**
     * Removes every message from a queue.
     *
     * @param queue the queue's name
     * @return how many messages were removed; 0 if the broker has no such queue
     * @throws BrokerManagementException if the broker cannot be asked
     */
    public synchronized int removeAllMessages(String queue) {
        if (!queueExists(queue)) {
            return 0;
        }
        return ((Number) operation(ResourceNames.QUEUE + queue, "removeAllMessages")).intValue();
    }

    /**
     * Has the broker deliver the messages its retention journal keeps for an address once more,
     * into one queue of that address.
     *
     * @param address the address whose retained messages to deliver again
     * @param queue the queue of that address to deliver them into
     * @return true if the broker replays; false if it keeps no retention journal
     * @throws BrokerManagementException if the replay fails or the broker cannot be asked
     */
    public synchronized boolean replay(String address, String queue) {
        // Artemis takes the target as "address::queue"; a bare queue name it accepts and ignores
        Message answer = request(message -> JMSManagementHelper.putOperationInvocation(
            message, ResourceNames.BROKER, "replay", address, address + "::" + queue, null));
        try {
            if (JMSManagementHelper.hasOperationSucceeded(answer)) {
                return true;
            }
            String reason = String.valueOf(JMSManagementHelper.getResult(answer));
            if (reason.contains(NO_RETENTION_CONFIGURED)) {
                return false;
            }
            throw new BrokerManagementException("The broker rejected the replay of address '" + address
                + "' into queue '" + queue + "': " + reason);
        } catch (BrokerManagementException e) {
            throw e;
        } catch (Exception e) {
            throw new BrokerManagementException("The broker's answer to the replay of address '" + address
                + "' cannot be read", e);
        }
    }

    /** Closes the connection the requests are made on. */
    @Override
    public synchronized void close() {
        closeConnection();
    }

    private long queueNumber(String queue, String attribute) {
        return ((Number) attribute(ResourceNames.QUEUE + queue, attribute)).longValue();
    }

    private Object attribute(String resource, String attribute) {
        Message answer = request(message -> JMSManagementHelper.putAttribute(message, resource, attribute));
        return resultOf(answer, "attribute '" + attribute + "' of '" + resource + "'");
    }

    private Object operation(String resource, String operation, Object... arguments) {
        Message answer = request(message ->
            JMSManagementHelper.putOperationInvocation(message, resource, operation, arguments));
        return resultOf(answer, "operation '" + operation + "' on '" + resource + "'");
    }

    private static Object resultOf(Message answer, String what) {
        try {
            Object result = JMSManagementHelper.getResult(answer);
            if (!JMSManagementHelper.hasOperationSucceeded(answer)) {
                throw new BrokerManagementException("The broker rejected the " + what + ": " + result);
            }
            return result;
        } catch (BrokerManagementException e) {
            throw e;
        } catch (Exception e) {
            throw new BrokerManagementException("The broker's answer to the " + what + " cannot be read", e);
        }
    }

    private Message request(RequestContent content) {
        try {
            openConnectionIfNeeded();
            if (replies == null) {
                replyQueue = session.createTemporaryQueue();
                replies = session.createConsumer(replyQueue);
            }
            Message request = session.createMessage();
            content.putInto(request);
            request.setJMSReplyTo(replyQueue);
            requests.send(request);
            Message answer = replies.receive(timeoutMs);
            if (answer == null) {
                // The answer may still arrive; the next request must not take it for its own
                abandonReplyQueue();
                throw BrokerManagementException.unreachable("The broker did not answer within " + timeoutMs + " ms", null);
            }
            return answer;
        } catch (BrokerManagementException e) {
            throw e;
        } catch (Exception e) {
            abandonReplyQueue();
            throw BrokerManagementException.unreachable("The broker cannot be asked: " + e.getMessage(), e);
        }
    }

    private void abandonReplyQueue() {
        try {
            if (replies != null) {
                replies.close();
            }
            if (replyQueue != null) {
                replyQueue.delete();
            }
        } catch (JMSException | RuntimeException e) {
            // A reply queue that cannot be removed goes with the connection
        } finally {
            replies = null;
            replyQueue = null;
        }
    }

    private static boolean contains(Object[] names, String name) {
        return names != null && Arrays.asList(names).contains(name);
    }

    @FunctionalInterface
    private interface RequestContent {
        void putInto(Message request) throws Exception;
    }

    /** A request to the broker's management that was not answered, was rejected or could not be sent. */
    public static final class BrokerManagementException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /** Whether the request could not be sent or was not answered, as opposed to a rejection. */
        private final boolean brokerUnreachable;

        /**
         * Creates the exception for a request the broker answered with a rejection.
         *
         * @param message what was asked and what the broker said
         */
        BrokerManagementException(String message) {
            this(message, null, false);
        }

        /**
         * Creates the exception for an answer of the broker that cannot be read.
         *
         * @param message what was asked
         * @param cause the exception the reading failed with
         */
        BrokerManagementException(String message, Throwable cause) {
            this(message, cause, false);
        }

        private BrokerManagementException(String message, Throwable cause, boolean brokerUnreachable) {
            super(message, cause);
            this.brokerUnreachable = brokerUnreachable;
        }

        /**
         * Creates the exception for a request that could not be sent or was not answered.
         *
         * @param message what happened
         * @param cause the exception the request failed with, or null
         * @return the exception
         */
        static BrokerManagementException unreachable(String message, Throwable cause) {
            return new BrokerManagementException(message, cause, true);
        }

        /**
         * Whether the broker could not be reached, as opposed to a broker that answered with a
         * rejection. Only the first is a disturbance that asking again can get past.
         *
         * @return true if the request could not be sent or was not answered
         */
        public boolean brokerUnreachable() {
            return brokerUnreachable;
        }
    }
}
