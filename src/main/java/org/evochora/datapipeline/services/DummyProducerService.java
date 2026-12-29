package org.evochora.datapipeline.services;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.evochora.datapipeline.api.contracts.SystemContracts.DummyMessage;
import org.evochora.datapipeline.api.resources.queues.IOutputQueueResource;
import org.evochora.datapipeline.api.services.Ports;
import org.evochora.datapipeline.api.services.Ports.Port;
import org.evochora.datapipeline.api.services.ServiceBindings;
import org.evochora.datapipeline.api.services.ServiceBindings.BoundPorts;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.typesafe.config.Config;

/**
 * A dummy producer service that sends Protobuf messages to an output queue.
 * It serves as a test service and a reference implementation.
 */
public class DummyProducerService extends AbstractService {

    /** The ports of this service. */
    private static final Ports PORTS = new Ports();
    private static final Port<IOutputQueueResource<DummyMessage>> OUTPUT = PORTS.add("output", IOutputQueueResource.class);

    /**
     * The settings of a {@link DummyProducerService}, read from its {@code settings} block. Every setting is
     * required; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys(AbstractService.Settings.KEYS);
        private static final String MESSAGE_INTERVAL = KEYS.add("message-interval");
        private static final String MESSAGE_PREFIX = KEYS.add("message-prefix");
        private static final String MAX_MESSAGES = KEYS.add("max-messages");
        private static final String METRICS_WINDOW = KEYS.add("metrics-window");

        /** The milliseconds between two messages. */
        private final long messageIntervalMs;

        /** What the content of every message begins with. */
        private final String messagePrefix;

        /** The messages after which the service stops; -1 for no limit. */
        private final long maxMessages;

        /** The milliseconds over which the throughput metric is averaged; whole seconds, at least one. */
        private final long metricsWindowMs;

        /** The settings every service has. */
        private final AbstractService.Settings base;

        /**
         * Reads the settings from the block of the service.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range; the message names the setting
         */
        private Settings(ConfigReader reader) {
            messageIntervalMs = reader.requiredDuration(MESSAGE_INTERVAL, 0);
            messagePrefix = reader.requiredString(MESSAGE_PREFIX);
            maxMessages = reader.requiredLong(MAX_MESSAGES);
            metricsWindowMs = reader.requiredDuration(METRICS_WINDOW, TimeUnit.SECONDS, 1000,
                SlidingWindowCounter.MAX_WINDOW_MS);
            base = new AbstractService.Settings(reader);
        }
    }

    private static final Logger logger = LoggerFactory.getLogger(DummyProducerService.class);

    private final IOutputQueueResource<DummyMessage> outputQueue;
    private final long messageIntervalMs;
    private final String messagePrefix;
    private final long maxMessages;

    private final AtomicLong messagesSent = new AtomicLong(0);
    private final SlidingWindowCounter throughputCounter;

    /**
     * Constructs the producer from its settings and resolves the output queue.
     *
     * @param name      The name of the service instance.
     * @param settings  The settings of the service, as {@link Settings} reads them.
     * @param bindings the bindings of the service, which this constructor binds to its ports
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown or out of its range,
     *                                       or a port the service needs is not bound
     */
    public DummyProducerService(String name, Config settings, ServiceBindings bindings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(PORTS));
    }

    private DummyProducerService(String name, Settings settings, BoundPorts ports) {
        super(name, settings.base, ports);
        this.messageIntervalMs = settings.messageIntervalMs;
        this.messagePrefix = settings.messagePrefix;
        this.maxMessages = settings.maxMessages;
        this.throughputCounter = new SlidingWindowCounter(settings.metricsWindowMs);

        this.outputQueue = required(OUTPUT);
    }

    @Override
    protected void run() throws InterruptedException {
        long messageCounter = 0;
        // Check both isStopRequested() (graceful) and isInterrupted() (forced)
        while (!isStopRequested() && !Thread.currentThread().isInterrupted() && (maxMessages == -1 || messageCounter < maxMessages)) {
            checkPause();

            DummyMessage message = DummyMessage.newBuilder()
                    .setId((int) messageCounter)
                    .setContent(messagePrefix + "-" + messageCounter)
                    .setTimestamp(System.currentTimeMillis())
                    .build();

            try {
                outputQueue.put(message);
                messagesSent.incrementAndGet();
                throughputCounter.recordCount();
                logger.debug("Sent message: {}", message.getContent());
                messageCounter++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                logger.debug("Producer interrupted while sending message");
                break;
            } catch (Exception e) {
                logger.warn("Failed to send message");
                recordError("SEND_ERROR", "Failed to send message", String.format("Message counter: %d", messageCounter));
            }

            if (messageIntervalMs > 0) {
                Thread.sleep(messageIntervalMs);
            }
        }
        if (maxMessages != -1 && messageCounter >= maxMessages) {
            logger.info("Reached max message limit of {}. Stopping service.", maxMessages);
        }
    }

    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        super.addCustomMetrics(metrics);
        
        metrics.put("messages_sent", messagesSent.get());
        metrics.put("throughput_per_sec", throughputCounter.getRate());
    }
}