package org.evochora.datapipeline;

import java.util.List;

import org.evochora.datapipeline.api.memory.IMemoryEstimatable;
import org.evochora.datapipeline.api.memory.MemoryEstimate;
import org.evochora.datapipeline.api.memory.SimulationParameters;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.junit.extensions.logging.ExpectLog;
import org.evochora.junit.extensions.logging.FailOnLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests of the memory estimate the {@link ServiceManager} logs once the pipeline has started:
 * memory a component takes outside the Java heap is reported as a figure of its own and never
 * compared with {@code -Xmx}.
 * <p>
 * The estimates are far larger than any heap a test runs with, so an estimate that was wrongly
 * counted into the heap would raise the warning, which the log watch would report. The tests
 * that read the line of the estimate watch the log from INFO on.
 */
@Tag("integration")
@ExtendWith(LogWatchExtension.class)
class ServiceManagerMemoryEstimateTest {

    private ServiceManager manager;

    /** A resource that only estimates: the size and the category come from its options. */
    public static class EstimatingResource implements IResource, IMemoryEstimatable {
        private final String name;
        private final long bytes;
        private final MemoryEstimate.Category category;

        /**
         * Creates the resource as the service manager does.
         *
         * @param name    The name of the resource
         * @param options {@code bytes} and {@code category} of the estimate
         */
        public EstimatingResource(String name, Config options) {
            this.name = name;
            this.bytes = options.getLong("bytes");
            this.category = MemoryEstimate.Category.valueOf(options.getString("category"));
        }

        @Override
        public List<MemoryEstimate> estimateWorstCaseMemory(SimulationParameters params) {
            return List.of(new MemoryEstimate(name, bytes, "a test estimate", category));
        }

        @Override
        public UsageState getUsageState(String usageType) {
            return UsageState.ACTIVE;
        }

        @Override
        public String getResourceName() {
            return name;
        }
    }

    private static final long ONE_TIB = 1L << 40;

    /** A pipeline with one service that runs until it is stopped and a simulation engine to estimate for. */
    private static Config pipeline(String estimatingResources) {
        return ConfigFactory.parseString("""
            pipeline {
              autoStart = true
              startupSequence = ["producer"]
              resources {
                "test-queue" {
                  className = "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue"
                  options { capacity = 10, metricsWindowSeconds = 30, coalescingDelayMs = 0, disableTimestamps = false, estimatedBytesPerItem = 0 }
                }
                %s
              }
              services {
                producer {
                  className = "org.evochora.datapipeline.services.DummyProducerService"
                  resources { output = "queue-out:test-queue" }
                  options { intervalMs = 60000, maxMessages = -1 }
                }
                "simulation-engine" {
                  className = "org.evochora.datapipeline.services.SimulationEngine"
                  options { environment { shape = [32, 32] } }
                }
              }
            }
            """.formatted(estimatingResources));
    }

    private static String estimating(String name, long bytes, MemoryEstimate.Category category) {
        return "\"" + name + "\" { className = \"" + EstimatingResource.class.getName()
            + "\", options { bytes = " + bytes + ", category = " + category.name() + " } }";
    }

    @AfterEach
    void stop() {
        if (manager != null) {
            manager.stopAll();
        }
    }

    @Test
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.INFO, messagePattern = "Memory peak estimate: .* \\(-Xmx\\), outside the heap: 1024\\.00 GB")
    void memoryOutsideTheHeapIsReportedBesideTheHeapAndNotCompared() {
        manager = new ServiceManager(pipeline(estimating("native-store", ONE_TIB, MemoryEstimate.Category.OUTSIDE_HEAP)));
    }

    @Test
    @FailOnLog(level = LogLevel.INFO)
    @ExpectLog(level = LogLevel.INFO, messagePattern = "Memory peak estimate: [^,]*, [^,]* worst-case, heap: [^,]* \\(-Xmx\\)")
    void withoutMemoryOutsideTheHeapTheLineSaysNothingOfIt() {
        manager = new ServiceManager(pipeline(""));
    }

    @Test
    @ExpectLog(level = LogLevel.WARN, messagePattern = "Worst-case estimate 2048\\.\\d+ GB exceeds heap .*\\. Largest: heap-store 2048\\.00 GB, (?!.*native-store).*")
    void theHeapWarningCountsAndNamesOnlyTheHeap() {
        manager = new ServiceManager(pipeline(
            estimating("heap-store", 2 * ONE_TIB, MemoryEstimate.Category.DATABASE) + "\n"
                + estimating("native-store", 4 * ONE_TIB, MemoryEstimate.Category.OUTSIDE_HEAP)));
    }
}
