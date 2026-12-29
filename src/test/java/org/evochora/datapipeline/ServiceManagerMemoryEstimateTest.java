package org.evochora.datapipeline;

import java.util.List;

import org.evochora.datapipeline.api.memory.EstimateAssumptions;
import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.ObjectLayout;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.services.ISimulationSource;
import org.evochora.datapipeline.api.services.Ports;
import org.evochora.datapipeline.api.services.ServiceBindings;
import org.evochora.datapipeline.services.AbstractService;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.FailOnLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests of the memory estimate the {@link ServiceManager} logs once the pipeline has started:
 * it is made only for a simulation running in this process, and memory a component takes outside
 * the Java heap, the JVM's own among it, is reported as a figure of its own and never compared
 * with {@code -Xmx}.
 * <p>
 * The estimates are far larger than any heap a test runs with, so an estimate that was wrongly
 * counted into the heap would raise the warning, which the log watch would report. The tests
 * that read the line of the estimate watch the log from INFO on.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class ServiceManagerMemoryEstimateTest {

    private ServiceManager manager;

    /** A resource that only estimates: the size and the category come from its settings. */
    public static class EstimatingResource implements IResource, IMemoryEstimatable {
        private final String name;
        private final long bytes;
        private final MemoryEstimate.Category category;

        /**
         * Creates the resource as the service manager does.
         *
         * @param name    The name of the resource
         * @param settings {@code bytes} and {@code category} of the estimate
         */
        public EstimatingResource(String name, Config settings) {
            this.name = name;
            this.bytes = settings.getLong("bytes");
            this.category = MemoryEstimate.Category.valueOf(settings.getString("category"));
        }

        @Override
        public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
            return List.of(new MemoryEstimate(name, bytes, "a test estimate", category));
        }

        @Override
        public UsageState getUsageState() {
            return UsageState.ACTIVE;
        }

        @Override
        public String getResourceName() {
            return name;
        }
    }

    /** A simulation that runs in this process until it is stopped and gives the parameters to estimate for. */
    public static class SimulationSource extends AbstractService implements ISimulationSource {

        /**
         * Creates the service as the service manager does.
         *
         * @param name      The name of the service
         * @param settings  The settings every service has
         * @param resources Not used
         */
        public SimulationSource(String name, Config settings, ServiceBindings bindings) {
            super(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)), bindings.bind(new Ports()));
        }

        @Override
        protected void run() throws InterruptedException {
            while (!isStopRequested()) {
                checkPause();
                Thread.sleep(10);
            }
        }

        @Override
        public String getRunId() {
            return "estimated-run";
        }

        @Override
        public SimulationParameters getMemoryEstimationParameters() {
            return new SimulationParameters(new int[] {32, 32}, 1, 5, 10, 1,
                new EstimateAssumptions(0.0001, 0.5, 0.1, 2, 8, 2, 1, 10_000, 20_000), ObjectLayout.ofRunningJvm(), 0);
        }
    }

    private static final long ONE_TIB = 1L << 40;

    /** A pipeline with a simulation running in this process, to estimate for. */
    private static Config pipeline(String estimatingResources) {
        return pipeline(estimatingResources, "[\"producer\", \"simulation\"]");
    }

    /** A pipeline with one service that runs until it is stopped and the given services started. */
    private static Config pipeline(String estimatingResources, String startupSequence) {
        return ConfigFactory.parseString("""
            startup.auto-start = true
            startup.sequence = %s
            startup.excluded-resources = []
            resources {
              "test-queue" {
                class-name = "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue"
                settings { capacity = 10, metrics-window-seconds = 30, coalescing-delay-ms = 0, disable-timestamps = false, estimated-bytes-per-item = 0 }
              }
              %s
            }
            services {
              producer {
                class-name = "org.evochora.datapipeline.services.DummyProducerService"
                resources { output { resource = test-queue } }
                settings { interval-ms = 60000, max-messages = -1, message-prefix = "Message", metrics-window-seconds = 30, shutdown-timeout = 5 }
              }
              simulation {
                class-name = "org.evochora.datapipeline.ServiceManagerMemoryEstimateTest$SimulationSource"
                settings { shutdown-timeout = 5 }
                resources {}
              }
              "simulation-engine" {
                class-name = "org.evochora.datapipeline.services.SimulationEngine"
                resources {}
                settings {
                  environment { shape = [32, 32] }
                  shutdown-timeout = 5
                  memory-estimate {
                      organism-density-factor = 0.0001
                      cell-occupancy = 0.5
                      cell-changes-per-organism-tick = 0.1
                      avg-call-stack-depth = 2
                      avg-persistent-state-procedures = 8
                      avg-data-stack-depth = 2
                      avg-location-stack-depth = 1
                      generation-ticks = 10000
                      max-cells-per-organism = 20000
                  }
                }
              }
            }
            """.formatted(startupSequence, estimatingResources));
    }

    private static String estimating(String name, long bytes, MemoryEstimate.Category category) {
        return "\"" + name + "\" { class-name = \"" + EstimatingResource.class.getName()
            + "\", settings { bytes = " + bytes + ", category = " + category.name() + " } }";
    }

    @AfterEach
    void stop() {
        if (manager != null) {
            manager.stopAll();
        }
    }

    @Test
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.INFO, messagePattern = "Memory estimate: [^,]*, heap: [^,]* \\(-Xmx\\), outside the heap: 1024\\.\\d\\d GB")
    void memoryOutsideTheHeapIsReportedBesideTheHeapAndNotCompared() {
        manager = new ServiceManager(pipeline(estimating("native-store", ONE_TIB, MemoryEstimate.Category.OUTSIDE_HEAP)));
    }

    /**
     * The JVM's own memory is a fixed part and a share of the maximum heap, outside the heap. A
     * resource that takes that share back leaves the fixed part as the figure outside the heap.
     */
    @Test
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.INFO, messagePattern = "Memory estimate: [^,]*, heap: [^,]* \\(-Xmx\\), outside the heap: 250\\.0 MB")
    void theJvmTakesAFixedPartAndTwoPercentOfTheHeapOutsideTheHeap() {
        long heapShare = Runtime.getRuntime().maxMemory() / 50;
        manager = new ServiceManager(pipeline(estimating("heap-share-taken-back", -heapShare, MemoryEstimate.Category.OUTSIDE_HEAP)));
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Memory estimate 2048\\.\\d+ GB exceeds heap [^:]*: start again with a larger heap"
        + " \\(-Xmx2049g\\) or use a smaller environment")
    void theHeapWarningCountsOnlyTheHeapAndNamesTheEstimateInWholeGigabytes() {
        manager = new ServiceManager(pipeline(
            estimating("heap-store", 2 * ONE_TIB, MemoryEstimate.Category.DATABASE) + "\n"
                + estimating("native-store", 4 * ONE_TIB, MemoryEstimate.Category.OUTSIDE_HEAP)));
    }

    /**
     * A simulation engine that is configured but does not run in this process gives no estimate:
     * only a running simulation knows the environment and the recording to estimate for.
     */
    @Test
    @FailOnLog(level = LogLevel.INFO)
    void withoutASimulationInThisProcessNothingIsEstimated() {
        manager = new ServiceManager(pipeline(estimating("heap-store", 2 * ONE_TIB, MemoryEstimate.Category.DATABASE),
            "[\"producer\"]"));
    }
}
