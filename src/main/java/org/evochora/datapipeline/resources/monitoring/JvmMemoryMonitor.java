package org.evochora.datapipeline.resources.monitoring;

import com.typesafe.config.Config;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.datapipeline.utils.monitoring.SlidingWindowCounter;
import org.evochora.util.ConfigReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Monitoring resource that exposes JVM-wide memory and runtime metrics with optional historical tracking,
 * and warns once when garbage collection takes too much of the time.
 * <p>
 * This resource provides both live JVM statistics and optional historical aggregates (max/avg) over a
 * configurable time window using {@link SlidingWindowCounter}. Historical tracking can be enabled
 * via background sampling or on-demand during metrics collection.
 * <p>
 * <strong>Settings</strong> (all required, shipped values in
 * {@code reference.conf}):
 * <ul>
 *   <li><strong>metrics-window:</strong> time window for historical metrics and for the garbage-collection
 *       warning; 0 disables both</li>
 *   <li><strong>sample-interval:</strong> interval of the background sampler; 0 samples on demand,
 *       during {@link #getMetrics()} calls only, and disables the garbage-collection warning</li>
 *   <li><strong>gc-time-warn-threshold:</strong> share of a window, between 0 and 1 exclusive, that garbage
 *       collection may hold the node stopped before the warning is logged</li>
 * </ul>
 * <p>
 * <strong>Sampling Modes:</strong>
 * <ul>
 *   <li><strong>Background Sampling (sample-interval > 0):</strong> Dedicated thread samples
 *       metrics at regular intervals. Provides accurate historical data independent of API polling.</li>
 *   <li><strong>On-Demand Sampling (sample-interval = 0):</strong> Metrics are sampled only
 *       when {@link #getMetrics()} is called. Historical data reflects API polling frequency.</li>
 *   <li><strong>Live Only (metrics-window = 0):</strong> No historical tracking, only live metrics.</li>
 * </ul>
 * <p>
 * <strong>Garbage-Collection Warning:</strong> With background sampling, each sample also reads the total
 * pause time of the garbage collectors (see {@link GcPauseShare#reportsPauses(String)}). Once a whole window
 * has passed, the share of it spent in pauses is compared with {@code gc-time-warn-threshold}; the first
 * window above it is logged as a WARN and recorded as an error, later ones are not.
 * <p>
 * <strong>Exposed Metrics:</strong>
 * <ul>
 *   <li><strong>Live Heap:</strong> jvm_heap_used_mb, jvm_heap_used_percent, jvm_heap_committed_mb</li>
 *   <li><strong>Historical Heap:</strong> jvm_heap_used_mb_max, jvm_heap_used_mb_avg, 
 *       jvm_heap_used_percent_max, jvm_heap_used_percent_avg (if metrics-window > 0)</li>
 *   <li><strong>Threads:</strong> jvm_thread_count, jvm_thread_count_max, jvm_thread_count_avg</li>
 *   <li><strong>File Descriptors:</strong> os_open_file_descriptors, os_fd_usage_percent, 
 *       os_fd_usage_percent_max, os_fd_usage_percent_avg</li>
 * </ul>
 * <p>
 * <strong>Performance:</strong> O(1) recording. Metrics retrieval is O(1) for live metrics,
 * O(metrics-window) for historical aggregates.
 * <p>
 * <strong>Thread Safety:</strong> All operations are thread-safe. Background sampler thread
 * (if enabled) runs at low priority and is automatically stopped on {@link #close()}.
 * <p>
 * <strong>Health Check:</strong> Unhealthy once the garbage-collection warning, a failed sample or a
 * sampler that did not stop has been recorded.
 */
public class JvmMemoryMonitor extends AbstractResource implements AutoCloseable {
    
    /**
     * The settings of a {@link JvmMemoryMonitor}, read from its {@code settings} block. Every setting is
     * required; the shipped values stand in {@code reference.conf}.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String METRICS_WINDOW = KEYS.add("metrics-window");
        private static final String SAMPLE_INTERVAL = KEYS.add("sample-interval");
        private static final String GC_TIME_WARN_THRESHOLD = KEYS.add("gc-time-warn-threshold");

        /**
         * The milliseconds over which the historical metrics and the share of garbage collection are
         * measured, whole seconds; 0 for neither.
         */
        private final long metricsWindowMs;

        /**
         * The milliseconds between two background samples; 0 for no background sampling, which also
         * leaves the share of garbage collection unmeasured.
         */
        private final long sampleIntervalMs;

        /**
         * The share of a window in which garbage collection may hold the node stopped before the monitor
         * warns, between 0 and 1, both excluded.
         */
        private final double gcTimeWarnThreshold;

        /**
         * Reads the settings from the block of the resource.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, of the wrong type or out of
         *                                       its range; the message names the setting
         */
        private Settings(ConfigReader reader) {
            metricsWindowMs = reader.requiredDuration(METRICS_WINDOW, TimeUnit.SECONDS, 0,
                SlidingWindowCounter.MAX_WINDOW_MS);
            sampleIntervalMs = reader.requiredDuration(SAMPLE_INTERVAL, 0);
            gcTimeWarnThreshold = reader.requiredDouble(GC_TIME_WARN_THRESHOLD);
            if (!(gcTimeWarnThreshold > 0.0 && gcTimeWarnThreshold < 1.0)) {
                throw reader.invalid(GC_TIME_WARN_THRESHOLD,
                    "must lie between 0 and 1, both excluded, but was " + gcTimeWarnThreshold);
            }
        }
    }

    private static final Logger log = LoggerFactory.getLogger(JvmMemoryMonitor.class);
    
    private final Runtime runtime;
    private final MemoryMXBean memoryBean;
    private final long startTime;
    private final long metricsWindowMs;
    private final long sampleIntervalMs;

    // Garbage-collection warning: the collectors whose time is pause time, and the window over it
    private final GarbageCollectorMXBean[] pauseCollectors;
    private final GcPauseShare gcPauseShare;
    
    // Historical tracking for key metrics (O(1) recording, O(metrics-window) retrieval)
    private final SlidingWindowCounter heapUsedMbTracker;
    private final SlidingWindowCounter heapUsedPercentTracker;
    private final SlidingWindowCounter threadCountTracker;
    private final SlidingWindowCounter fdUsagePercentTracker;
    
    // Background sampling thread (optional)
    private final Thread samplerThread;
    private final AtomicBoolean running = new AtomicBoolean(true);
    
    /**
     * Creates a new JVM memory monitor with optional historical tracking.
     *
     * @param name The resource name (from configuration).
     * @param settings Configuration settings, all required, as {@link Settings} reads them.
     * @throws org.evochora.util.InvalidConfigurationException if a setting is missing, unknown, of the wrong type or out
     *                                       of its range.
     */
    public JvmMemoryMonitor(String name, Config settings) {
        this(name, new Settings(ConfigReader.ofEntry(settings, Settings.KEYS)));
    }

    private JvmMemoryMonitor(String name, Settings settings) {
        super(name);

        this.metricsWindowMs = settings.metricsWindowMs;
        this.sampleIntervalMs = settings.sampleIntervalMs;
        this.runtime = Runtime.getRuntime();
        this.memoryBean = ManagementFactory.getMemoryMXBean();
        this.startTime = ManagementFactory.getRuntimeMXBean().getStartTime();
        
        // Initialize sliding window trackers (only if historical tracking enabled)
        if (metricsWindowMs > 0) {
            this.heapUsedMbTracker = new SlidingWindowCounter(metricsWindowMs);
            this.heapUsedPercentTracker = new SlidingWindowCounter(metricsWindowMs);
            this.threadCountTracker = new SlidingWindowCounter(metricsWindowMs);
            this.fdUsagePercentTracker = new SlidingWindowCounter(metricsWindowMs);
        } else {
            this.heapUsedMbTracker = null;
            this.heapUsedPercentTracker = null;
            this.threadCountTracker = null;
            this.fdUsagePercentTracker = null;
        }
        
        this.pauseCollectors = ManagementFactory.getGarbageCollectorMXBeans().stream()
            .filter(collector -> GcPauseShare.reportsPauses(collector.getName()))
            .toArray(GarbageCollectorMXBean[]::new);

        // Start background sampler thread (only if configured)
        if (sampleIntervalMs > 0 && metricsWindowMs > 0) {
            this.gcPauseShare = new GcPauseShare(TimeUnit.MILLISECONDS.toNanos(metricsWindowMs),
                settings.gcTimeWarnThreshold, System.nanoTime(), pauseMillis());
            this.samplerThread = new Thread(this::samplerLoop, "JvmMemoryMonitor-Sampler");
            this.samplerThread.setDaemon(true);
            this.samplerThread.setPriority(Thread.MIN_PRIORITY);  // Low priority, don't interfere with main work
            this.samplerThread.start();
            log.debug("JVM memory monitor '{}' started with background sampling (window={}s, sampleInterval={}ms)", 
                name, TimeUnit.MILLISECONDS.toSeconds(metricsWindowMs), sampleIntervalMs);
        } else if (metricsWindowMs > 0) {
            this.gcPauseShare = null;
            this.samplerThread = null;
            log.debug("JVM memory monitor '{}' started with on-demand sampling (window={}s)", 
                name, TimeUnit.MILLISECONDS.toSeconds(metricsWindowMs));
        } else {
            this.gcPauseShare = null;
            this.samplerThread = null;
            log.debug("JVM memory monitor '{}' started (live metrics only)", name);
        }
    }

    /** The time the garbage collectors have held the node stopped since the JVM started. */
    private long pauseMillis() {
        long total = 0;
        for (GarbageCollectorMXBean collector : pauseCollectors) {
            long millis = collector.getCollectionTime();
            // A collector that does not know its time reports a negative value
            if (millis > 0) {
                total += millis;
            }
        }
        return total;
    }

    /** Warns once when a whole window has passed in which garbage collection took too much time. */
    private void checkGcPauseShare() {
        OptionalDouble share = gcPauseShare.sample(System.nanoTime(), pauseMillis());
        if (share.isPresent()) {
            long percent = Math.round(share.getAsDouble() * 100);
            log.warn("JVM memory monitor '{}': garbage collection takes {} % of the time; a larger heap makes the node faster (-Xmx)",
                getResourceName(), percent);
            recordError("GC_TIME_HIGH", "Garbage collection takes too much of the time",
                "Share: " + percent + " % of " + TimeUnit.MILLISECONDS.toSeconds(metricsWindowMs) + " s");
        }
    }
    
    /**
     * Background sampler loop that records JVM metrics at regular intervals.
     * <p>
     * This method runs in a separate daemon thread and samples heap, thread, and FD metrics
     * every {@code sample-interval}. The loop terminates gracefully when {@link #close()}
     * is called or the thread is interrupted.
     */
    private void samplerLoop() {
        log.debug("JVM memory monitor '{}' sampler thread started", getResourceName());
        
        while (running.get()) {
            try {
                // Sample current JVM state
                sampleJvmMetrics();
                checkGcPauseShare();
                
                // Sleep until next sample
                Thread.sleep(sampleIntervalMs);
                
            } catch (InterruptedException e) {
                log.debug("JVM memory monitor '{}' sampler thread interrupted", getResourceName());
                break;
            } catch (Exception e) {
                log.warn("JVM memory monitor '{}' failed to sample metrics: {}", 
                    getResourceName(), e.getMessage());
                recordError("SAMPLING_FAILED", "Failed to sample JVM metrics", String.valueOf(e.getMessage()));
                // Continue sampling despite errors
            }
        }
        
        log.debug("JVM memory monitor '{}' sampler thread stopped", getResourceName());
    }
    
    /**
     * Samples current JVM metrics and records them in sliding window trackers.
     * <p>
     * This method is called either by the background sampler thread (if enabled) or
     * during {@link #addCustomMetrics(Map)} for on-demand sampling.
     * All operations are O(1) thanks to {@link SlidingWindowCounter#recordValue(double)}.
     */
    private void sampleJvmMetrics() {
        if (metricsWindowMs == 0) {
            return;  // Historical tracking disabled
        }
        
        // Sample heap metrics
        long maxMemory = runtime.maxMemory();
        long totalMemory = runtime.totalMemory();
        long freeMemory = runtime.freeMemory();
        long usedMemory = totalMemory - freeMemory;
        
        double usedMemoryMb = usedMemory / 1_048_576.0;
        double usedPercent = (usedMemory * 100.0) / maxMemory;
        
        heapUsedMbTracker.recordValue(usedMemoryMb);
        heapUsedPercentTracker.recordValue(usedPercent);
        
        // Sample thread metrics
        int threadCount = ManagementFactory.getThreadMXBean().getThreadCount();
        threadCountTracker.recordValue(threadCount);
        
        // Sample file descriptor metrics (Unix only)
        try {
            java.lang.management.OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
            if (osBean instanceof com.sun.management.UnixOperatingSystemMXBean unix) {
                long openFDs = unix.getOpenFileDescriptorCount();
                long maxFDs = unix.getMaxFileDescriptorCount();
                double fdUsagePercent = maxFDs > 0 ? (openFDs * 100.0) / maxFDs : 0.0;
                
                fdUsagePercentTracker.recordValue(fdUsagePercent);
            }
        } catch (Exception e) {
            // Ignore - not available on all platforms
        }
    }
    
    /**
     * Adds JVM memory and runtime metrics with optional historical tracking.
     * <p>
     * This method retrieves live metrics and computes historical aggregates (max/avg)
     * from the sliding window trackers. If on-demand sampling is enabled (no background thread),
     * it also records the current sample.
     *
     * @param metrics Mutable map to add metrics to (already contains base error_count from AbstractResource).
     */
    @Override
    protected void addCustomMetrics(Map<String, Number> metrics) {
        // On-demand sampling (if no background thread)
        if (samplerThread == null && metricsWindowMs > 0) {
            sampleJvmMetrics();
        }
        
        // Live heap metrics from Runtime
        long maxMemory = runtime.maxMemory();
        long totalMemory = runtime.totalMemory();
        long freeMemory = runtime.freeMemory();
        long usedMemory = totalMemory - freeMemory;
        
        // Detailed heap usage via MemoryMXBean
        MemoryUsage heapUsage = memoryBean.getHeapMemoryUsage();
        long committedMemory = heapUsage.getCommitted();
        
        // Calculate derived metrics
        double usedMemoryMb = usedMemory / 1_048_576.0;
        double usedPercent = (usedMemory * 100.0) / maxMemory;
        
        // --- LIVE HEAP METRICS ---
        metrics.put("jvm_heap_max_bytes", maxMemory);
        metrics.put("jvm_heap_committed_bytes", committedMemory);
        metrics.put("jvm_heap_used_bytes", usedMemory);
        metrics.put("jvm_heap_free_bytes", maxMemory - usedMemory);
        
        metrics.put("jvm_heap_max_mb", maxMemory / 1_048_576.0);
        metrics.put("jvm_heap_committed_mb", committedMemory / 1_048_576.0);
        metrics.put("jvm_heap_used_mb", usedMemoryMb);
        metrics.put("jvm_heap_free_mb", (maxMemory - usedMemory) / 1_048_576.0);
        
        metrics.put("jvm_heap_used_percent", usedPercent);
        metrics.put("jvm_heap_committed_percent", (committedMemory * 100.0) / maxMemory);
        
        // --- HISTORICAL HEAP METRICS (only if tracking enabled) ---
        if (metricsWindowMs > 0) {
            metrics.put("jvm_heap_used_mb_max", heapUsedMbTracker.getWindowMax());
            metrics.put("jvm_heap_used_mb_avg", heapUsedMbTracker.getWindowAverage());
            metrics.put("jvm_heap_used_percent_max", heapUsedPercentTracker.getWindowMax());
            metrics.put("jvm_heap_used_percent_avg", heapUsedPercentTracker.getWindowAverage());
        }
        
        // --- THREAD METRICS ---
        int threadCount = ManagementFactory.getThreadMXBean().getThreadCount();
        int peakThreadCount = ManagementFactory.getThreadMXBean().getPeakThreadCount();
        int daemonThreadCount = ManagementFactory.getThreadMXBean().getDaemonThreadCount();
        
        metrics.put("jvm_thread_count", threadCount);
        metrics.put("jvm_thread_peak_count", peakThreadCount);
        metrics.put("jvm_daemon_thread_count", daemonThreadCount);
        
        if (metricsWindowMs > 0) {
            metrics.put("jvm_thread_count_max", threadCountTracker.getWindowMax());
            metrics.put("jvm_thread_count_avg", threadCountTracker.getWindowAverage());
        }
        
        // --- FILE DESCRIPTOR METRICS (Unix-like systems only) ---
        try {
            java.lang.management.OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
            if (osBean instanceof com.sun.management.UnixOperatingSystemMXBean unix) {
                long openFDs = unix.getOpenFileDescriptorCount();
                long maxFDs = unix.getMaxFileDescriptorCount();
                double fdUsagePercent = maxFDs > 0 ? (openFDs * 100.0) / maxFDs : 0.0;
                
                metrics.put("os_open_file_descriptors", openFDs);
                metrics.put("os_max_file_descriptors", maxFDs);
                metrics.put("os_fd_usage_percent", fdUsagePercent);
                
                if (metricsWindowMs > 0) {
                    metrics.put("os_fd_usage_percent_max", fdUsagePercentTracker.getWindowMax());
                    metrics.put("os_fd_usage_percent_avg", fdUsagePercentTracker.getWindowAverage());
                }
            }
        } catch (Exception e) {
            // Ignore - not available on all platforms (Windows)
        }
        
        // --- RUNTIME METRICS ---
        long uptimeMs = System.currentTimeMillis() - startTime;
        metrics.put("jvm_uptime_seconds", uptimeMs / 1000.0);
        
        // Configuration metadata
        metrics.put("metrics_window_ms", metricsWindowMs);
        if (metricsWindowMs > 0) {
            metrics.put("metrics_sample_interval_ms", sampleIntervalMs);
            metrics.put("metrics_background_sampling", sampleIntervalMs > 0 ? 1 : 0);
        }
    }
    
    /**
     * Returns the usage state for this monitoring resource.
     * <p>
     * JvmMemoryMonitor is always active (live queries always work, background sampler
     * continuously runs if enabled).
     *
     * @return Always {@link UsageState#ACTIVE}.
     */
    @Override
    public IResource.UsageState getUsageState() {
        return IResource.UsageState.ACTIVE;
    }
    
    /**
     * Stops the background sampler thread (if running) and releases resources.
     * <p>
     * This method is called automatically by the resource lifecycle manager
     * when the pipeline is shut down.
     *
     * @throws Exception if thread interruption fails (unlikely).
     */
    @Override
    public void close() throws Exception {
        if (samplerThread != null) {
            log.debug("Stopping JVM memory monitor '{}'", getResourceName());
            running.set(false);
            samplerThread.interrupt();
            
            try {
                samplerThread.join(2000);  // Bounded wait for a clean shutdown
                if (samplerThread.isAlive()) {
                    log.warn("JVM memory monitor '{}' sampler thread did not stop within timeout", getResourceName());
                    recordError("SAMPLER_STOP_TIMEOUT", "Sampler thread did not stop within timeout", getResourceName());
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.debug("Interrupted while waiting for JVM memory monitor '{}' to stop", getResourceName());
            }
        }
    }
}
