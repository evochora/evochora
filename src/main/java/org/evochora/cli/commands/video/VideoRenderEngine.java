package org.evochora.cli.commands.video;

import java.io.File;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.evochora.datapipeline.api.contracts.DeltaType;
import org.evochora.datapipeline.api.contracts.SimulationMetadata;
import org.evochora.datapipeline.api.contracts.TickData;
import org.evochora.datapipeline.api.contracts.TickDataChunk;
import org.evochora.datapipeline.api.contracts.TickDelta;
import org.evochora.datapipeline.api.resources.storage.BatchFileListResult;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.evochora.datapipeline.api.resources.storage.StoragePath;
import org.evochora.datapipeline.utils.BuildRevisionCheck;
import org.evochora.datapipeline.utils.MetadataConfigHelper;
import org.evochora.runtime.model.EnvironmentProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Video rendering engine that orchestrates the rendering pipeline.
 * <p>
 * Handles storage access, ffmpeg process management,
 * and single/multi-threaded rendering loops with optimized sampling support. It writes what it
 * reports to the outputs of the command that runs it.
 */
public class VideoRenderEngine {

    private static final Logger LOGGER = LoggerFactory.getLogger(VideoRenderEngine.class);

    private final VideoRenderOptions options;
    private final java.util.function.Supplier<IBatchStorageRead> storage;
    private final IVideoFrameRenderer frameRenderer;
    private final PrintWriter out;
    private final PrintWriter err;
    private final java.util.function.Function<String, RuntimeException> wrongCall;

    /** Interval at which the run recorded its ticks, read from the run's metadata. */
    private int recordingInterval = 1;

    /** Number of recorded ticks a chunk of the run holds, read from the run's metadata. */
    private int recordedTicksPerChunk = 1;

    /**
     * Container formats this command writes. mp4 and webm select their own encoder arguments;
     * the others are written with the default encoder and ffmpeg derives the container from the
     * output file name.
     */
    private static final java.util.Set<String> SUPPORTED_FORMATS =
            java.util.Set.of("mkv", "mp4", "avi", "mov", "webm");

    /**
     * Creates an engine bound to one set of command line options, one frame renderer and the
     * storage the run is read from.
     * <p>
     * The references are stored as given; no storage or ffmpeg process is touched until
     * {@link #execute()} is called.
     *
     * @param options       the video rendering options that control tick range, sampling,
     *                      output file and encoder settings.
     * @param frameRenderer the renderer producing the pixel data of each frame; when more than
     *                      one thread is configured, the engine derives one instance per thread
     *                      from it.
     * @param storage       the storage the run is read from, asked for once the options have been
     *                      validated; the command {@code video} builds it from its options.
     * @param out           the output for what the rendering reports: its progress and its result
     * @param err           the output for its errors
     * @param wrongCall     creates the report of a wrong call from what is wrong with it, which the
     *                      engine throws; the subcommand that runs the engine supplies its own
     */
    public VideoRenderEngine(VideoRenderOptions options, IVideoFrameRenderer frameRenderer,
                             java.util.function.Supplier<IBatchStorageRead> storage,
                             PrintWriter out, PrintWriter err,
                             java.util.function.Function<String, RuntimeException> wrongCall) {
        this.options = options;
        this.frameRenderer = frameRenderer;
        this.storage = storage;
        this.out = out;
        this.err = err;
        this.wrongCall = wrongCall;
    }

    /**
     * Executes the video rendering pipeline.
     *
     * @return Exit code (0 for success, non-zero for failure).
     * @throws Exception if reading the recorded ticks, writing frames to ffmpeg or waiting for
     *                   the ffmpeg process fails, in particular when ffmpeg terminates while
     *                   frames are still being written. Conditions detected before encoding
     *                   starts, such as a run without metadata or an ffmpeg binary that cannot
     *                   be launched, are reported on the error output and signalled through the
     *                   return value instead.
     * @throws RuntimeException the report of a wrong call, as the {@code wrongCall} given to the
     *                          constructor creates it, if a switch has a value that cannot be:
     *                          checked before the storage is asked for, and for the switches of
     *                          the renderer when it is initialised
     */
    public Integer execute() throws Exception {
        checkOptions();
        keepCoresFree();

        // Initialize storage
        IBatchStorageRead storage = initializeStorage();

        // Resolve run ID
        String targetRunId = resolveRunId(storage);
        if (targetRunId == null) return 1;

        // Load metadata and initialize renderer
        EnvironmentProperties envProps = loadMetadataAndInit(storage, targetRunId);
        if (envProps == null) return 1;

        // Scan batch files and determine tick range
        BatchScanResult scanResult = scanBatchFiles(storage, targetRunId);

        // Calculate effective tick range
        long effectiveStartTick = options.startTick != null ? options.startTick : 0;
        long effectiveEndTick = options.endTick != null ? options.endTick : Long.MAX_VALUE;
        long totalFrames = calculateTotalFrames(scanResult, effectiveStartTick, effectiveEndTick);

        // Let the renderer read in advance what it needs over the whole range, which ends at the
        // run's last recorded tick when no end tick was given
        long prepareEndTick = scanResult.maxTick >= 0 ? Math.min(effectiveEndTick, scanResult.maxTick) : effectiveEndTick;
        try {
            frameRenderer.prepare(storage, scanResult.batchPaths, targetRunId, effectiveStartTick, prepareEndTick,
                options.samplingInterval);
        } catch (IllegalArgumentException e) {
            // What the user asked for cannot be done with what the renderer found: an option or a
            // file of theirs. That is said in a line, as every condition met before encoding is;
            // a fault in the recorded data or in reading it is not caught here.
            err.println(e.getMessage());
            return 1;
        }

        // Resolve output file and format
        String format = options.format.toLowerCase(Locale.ROOT);
        File outputFile = resolveOutputFile(format);

        // Start ffmpeg
        Process ffmpeg = startFfmpeg(outputFile, format);
        if (ffmpeg == null) return 1;

        // Start ffmpeg output reader
        AtomicBoolean ffmpegDied = new AtomicBoolean(false);
        Thread outputReader = startFfmpegOutputReader(ffmpeg, ffmpegDied);

        int width = frameRenderer.getImageWidth();
        int height = frameRenderer.getImageHeight();
        out.println(String.format("Video: %dx%d, %d frames, %d fps", width, height, totalFrames, options.fps));

        // Render
        AtomicBoolean shutdownRequested = new AtomicBoolean(false);
        Thread shutdownHook = null;

        try (OutputStream ffmpegInput = ffmpeg.getOutputStream();
             WritableByteChannel channel = Channels.newChannel(ffmpegInput)) {

            AtomicLong framesWritten = new AtomicLong(0);
            long startTime = System.currentTimeMillis();

            if (options.threadCount == 1) {
                shutdownHook = createShutdownHook(shutdownRequested, null);
                Runtime.getRuntime().addShutdownHook(shutdownHook);

                renderSingleThreaded(storage, scanResult.batchPaths, channel,
                    effectiveStartTick, effectiveEndTick, framesWritten,
                    totalFrames, startTime, shutdownRequested, ffmpeg, ffmpegDied);
            } else {
                ExecutorService executor = Executors.newFixedThreadPool(options.threadCount);
                shutdownHook = createShutdownHook(shutdownRequested, executor);
                Runtime.getRuntime().addShutdownHook(shutdownHook);

                renderMultiThreaded(storage, scanResult.batchPaths, channel, executor,
                    effectiveStartTick, effectiveEndTick, framesWritten,
                    totalFrames, startTime, shutdownRequested, ffmpeg, ffmpegDied);

                executor.shutdown();
                executor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
            }

            removeShutdownHook(shutdownHook);
            out.println("\nFinished rendering. Closing...");

        } catch (Exception e) {
            removeShutdownHook(shutdownHook);
            throw e;
        }

        // Wait for ffmpeg to finish
        try {
            outputReader.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        int exitCode = ffmpeg.waitFor();
        if (exitCode == 0) {
            out.println("Video created: " + outputFile.getAbsolutePath());
            return 0;
        } else {
            err.println("ffmpeg failed with exit code " + exitCode);
            return 1;
        }
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Chunk rendering (unified logic for both single/multi-threaded)
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * Processes a chunk and renders frames at sample tick intervals.
     * Returns rendered frames as pixel arrays (int[]) for zero-copy writing.
     */
    private List<int[]> renderChunkPixels(TickDataChunk chunk, IVideoFrameRenderer renderer,
                                          long effectiveStartTick, long effectiveEndTick,
                                          int samplingInterval) {
        List<int[]> frames = new ArrayList<>();

        if (samplingInterval == 1) {
            // Incremental rendering - every tick
            renderChunkIncremental(chunk, renderer, effectiveStartTick, effectiveEndTick, frames);
        } else {
            // Sampling mode - skip to sample ticks using accumulated deltas
            renderChunkSampled(chunk, renderer, effectiveStartTick, effectiveEndTick, samplingInterval, frames);
        }

        return frames;
    }

    private void renderChunkIncremental(TickDataChunk chunk, IVideoFrameRenderer renderer,
                                        long effectiveStartTick, long effectiveEndTick,
                                        List<int[]> frames) {
        // Render snapshot
        TickData snapshot = chunk.getSnapshot();
        long snapshotTick = snapshot.getTickNumber();
        int[] pixelData = renderer.renderSnapshot(snapshot);

        if (snapshotTick >= effectiveStartTick && snapshotTick <= effectiveEndTick) {
            frames.add(pixelData.clone());  // Clone because frameBuffer is reused
        }

        // Render deltas
        for (TickDelta delta : chunk.getDeltasList()) {
            long deltaTick = delta.getTickNumber();
            pixelData = renderer.renderDelta(delta);

            if (deltaTick >= effectiveStartTick && deltaTick <= effectiveEndTick) {
                frames.add(pixelData.clone());
            }
        }
    }

    private void renderChunkSampled(TickDataChunk chunk, IVideoFrameRenderer renderer,
                                    long effectiveStartTick, long effectiveEndTick,
                                    int samplingInterval, List<int[]> frames) {
        long chunkFirstTick = chunk.getFirstTick();
        long chunkLastTick = chunk.getLastTick();

        // Calculate sample tick range within this chunk
        long rangeStart = Math.max(chunkFirstTick, effectiveStartTick);
        long rangeEnd = Math.min(chunkLastTick, effectiveEndTick);
        long firstSampleInRange = ceilToMultiple(rangeStart, samplingInterval);

        if (firstSampleInRange > rangeEnd) {
            return; // No sample ticks in this chunk
        }

        TickData snapshot = chunk.getSnapshot();
        long snapshotTick = snapshot.getTickNumber();

        // Check if snapshot is a sample tick
        if (snapshotTick >= effectiveStartTick && snapshotTick <= effectiveEndTick
                && snapshotTick % samplingInterval == 0) {
            int[] pixelData = renderer.renderSnapshot(snapshot);
            frames.add(pixelData.clone());
        }

        // Process remaining sample ticks
        List<TickDelta> deltas = chunk.getDeltasList();
        long currentSampleTick = (firstSampleInRange == snapshotTick)
            ? firstSampleInRange + samplingInterval
            : firstSampleInRange;

        while (currentSampleTick <= rangeEnd) {
            // Reset state from snapshot
            renderer.applySnapshotState(snapshot);

            // Find best starting point (latest accumulated delta <= currentSampleTick)
            int startIdx = findAccumulatedDeltaIndex(deltas, currentSampleTick);

            // Apply deltas up to current sample tick
            for (int i = startIdx; i < deltas.size(); i++) {
                TickDelta delta = deltas.get(i);
                if (delta.getTickNumber() > currentSampleTick) break;
                renderer.applyDeltaState(delta);
            }

            // Render and store
            int[] pixelData = renderer.renderCurrentState();
            frames.add(pixelData.clone());

            currentSampleTick += samplingInterval;
        }
    }

    private int findAccumulatedDeltaIndex(List<TickDelta> deltas, long targetTick) {
        int startIdx = 0;
        for (int i = 0; i < deltas.size(); i++) {
            TickDelta d = deltas.get(i);
            if (d.getTickNumber() > targetTick) break;
            if (d.getDeltaType() == DeltaType.ACCUMULATED) {
                startIdx = i;
            }
        }
        return startIdx;
    }

    /**
     * Lowers the number of threads to what the machine has to spare: one core stays free on a
     * machine with two or three cores, two stay free from four cores on, and at least one thread
     * renders. The renderer's preparation reads the same option, so it keeps the cores free too.
     */
    private void keepCoresFree() {
        int cores = Runtime.getRuntime().availableProcessors();
        int free = cores >= 4 ? 2 : cores >= 2 ? 1 : 0;
        int usable = Math.max(1, cores - free);
        if (options.threadCount > usable) {
            out.println(String.format("Threads: %d of the %d asked for, %d of %d core(s) stay free",
                usable, options.threadCount, free, cores));
            options.threadCount = usable;
        }
    }

    /**
     * The most frames a chunk of the run gives: every recorded tick of it without sampling, else
     * the sample ticks that fall into the ticks it spans.
     */
    private long framesPerChunk() {
        if (options.samplingInterval == 1) {
            return recordedTicksPerChunk;
        }
        long ticksSpanned = (long) recordedTicksPerChunk * recordingInterval;
        return Math.max(1, (ticksSpanned + options.samplingInterval - 1) / options.samplingInterval);
    }

    private long ceilToMultiple(long value, int multiple) {
        return ((value + multiple - 1) / multiple) * multiple;
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Batch file filtering (unified logic)
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * Checks if a batch file should be processed based on tick range and sampling interval.
     * Returns true if the batch contains sample ticks within the effective range.
     */
    private boolean shouldProcessBatch(StoragePath batchPath, long effectiveStartTick,
                                       long effectiveEndTick, int samplingInterval) {
        // Parse tick range from filename (e.g., "batch_0_99.pb")
        String filename = batchPath.asString();
        int batchIdx = filename.lastIndexOf("/batch_");
        if (batchIdx < 0) return true;

        String batchName = filename.substring(batchIdx + 7);
        int firstUnderscore = batchName.indexOf('_');
        int dotPbIdx = batchName.indexOf(".pb");
        if (firstUnderscore <= 0 || dotPbIdx <= firstUnderscore) return true;

        try {
            long batchStartTick = Long.parseLong(batchName.substring(0, firstUnderscore));
            long batchEndTick = Long.parseLong(batchName.substring(firstUnderscore + 1, dotPbIdx));

            // Check if batch overlaps with effective range
            long rangeStart = Math.max(batchStartTick, effectiveStartTick);
            long rangeEnd = Math.min(batchEndTick, effectiveEndTick);
            if (rangeStart > rangeEnd) return false;

            // Check if batch contains any sample ticks
            long firstSampleInRange = ceilToMultiple(rangeStart, samplingInterval);
            return firstSampleInRange <= rangeEnd;

        } catch (NumberFormatException e) {
            return true; // Can't parse, process anyway
        }
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Single-threaded rendering
    // ─────────────────────────────────────────────────────────────────────────────

    private void renderSingleThreaded(IBatchStorageRead storage, List<StoragePath> batchPaths,
                                      WritableByteChannel channel, long effectiveStartTick,
                                      long effectiveEndTick, AtomicLong framesWritten,
                                      long totalFrames, long startTime,
                                      AtomicBoolean shutdownRequested,
                                      Process ffmpeg, AtomicBoolean ffmpegDied) throws Exception {
        out.println("Rendering: 1 thread, incremental (delta-optimized)");

        // Direct buffer for zero-copy writes (int[] → channel without byte conversion)
        int frameSize = frameRenderer.getImageWidth() * frameRenderer.getImageHeight() * 4;
        ByteBuffer directBuffer = ByteBuffer.allocateDirect(frameSize).order(ByteOrder.LITTLE_ENDIAN);
        long lastProgressUpdate = startTime;

        for (StoragePath batchPath : batchPaths) {
            if (shutdownRequested.get()) break;
            if (!shouldProcessBatch(batchPath, effectiveStartTick, effectiveEndTick, options.samplingInterval)) {
                continue;
            }

            // Collect all chunks: render loop needs random-access control flow (shutdown checks, progress tracking)
            List<TickDataChunk> chunks = new ArrayList<>();
            storage.forEachChunk(batchPath, chunks::add);

            for (TickDataChunk chunk : chunks) {
                if (shutdownRequested.get()) break;
                if (chunk.getLastTick() < effectiveStartTick || chunk.getFirstTick() > effectiveEndTick) {
                    continue;
                }
                if (!ffmpeg.isAlive() || ffmpegDied.get()) {
                    err.println("\nffmpeg died unexpectedly");
                    throw new RuntimeException("ffmpeg died");
                }

                // Render and write frames directly - zero-copy via DirectByteBuffer
                long written = renderChunkDirect(chunk, frameRenderer, channel, directBuffer,
                    effectiveStartTick, effectiveEndTick, options.samplingInterval);
                framesWritten.addAndGet(written);

                lastProgressUpdate = updateProgress(framesWritten.get(), totalFrames, startTime, lastProgressUpdate);
            }
        }
    }

    /**
     * Renders a chunk and writes frames directly to channel.
     * Uses zero-copy: int[] pixels written directly as bytes (bgr0 format).
     */
    private long renderChunkDirect(TickDataChunk chunk, IVideoFrameRenderer renderer,
                                   WritableByteChannel channel, ByteBuffer directBuffer,
                                   long effectiveStartTick, long effectiveEndTick,
                                   int samplingInterval) throws java.io.IOException {
        long written = 0;

        if (samplingInterval == 1) {
            // Incremental: render and write each frame immediately
            TickData snapshot = chunk.getSnapshot();
            long snapshotTick = snapshot.getTickNumber();
            int[] pixelData = renderer.renderSnapshot(snapshot);

            if (snapshotTick >= effectiveStartTick && snapshotTick <= effectiveEndTick) {
                writePixelsDirect(channel, directBuffer, pixelData);
                written++;
            }

            for (TickDelta delta : chunk.getDeltasList()) {
                long deltaTick = delta.getTickNumber();
                pixelData = renderer.renderDelta(delta);

                if (deltaTick >= effectiveStartTick && deltaTick <= effectiveEndTick) {
                    writePixelsDirect(channel, directBuffer, pixelData);
                    written++;
                }
            }
        } else {
            // Sampling mode: use pixel-based rendering with zero-copy write
            List<int[]> frames = renderChunkPixels(chunk, renderer,
                effectiveStartTick, effectiveEndTick, samplingInterval);
            for (int[] pixelData : frames) {
                writePixelsDirect(channel, directBuffer, pixelData);
                written++;
            }
        }

        return written;
    }

    /**
     * Writes pixel data directly to channel without byte-by-byte conversion.
     * Java int[] in little-endian memory = BGR0 format that ffmpeg expects.
     */
    private void writePixelsDirect(WritableByteChannel channel, ByteBuffer directBuffer,
                                   int[] pixelData) throws java.io.IOException {
        directBuffer.clear();
        directBuffer.asIntBuffer().put(pixelData);
        directBuffer.rewind();
        channel.write(directBuffer);
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Multi-threaded rendering
    // ─────────────────────────────────────────────────────────────────────────────

    private void renderMultiThreaded(IBatchStorageRead storage, List<StoragePath> batchPaths,
                                     WritableByteChannel channel, ExecutorService executor,
                                     long effectiveStartTick, long effectiveEndTick,
                                     AtomicLong framesWritten, long totalFrames, long startTime,
                                     AtomicBoolean shutdownRequested,
                                     Process ffmpeg, AtomicBoolean ffmpegDied) throws Exception {
        // Create renderer pool (one per thread)
        List<IVideoFrameRenderer> renderers = new ArrayList<>();
        for (int i = 0; i < options.threadCount; i++) {
            renderers.add(frameRenderer.createThreadInstance());
        }

        // Calculate safe in-flight limit based on memory
        // Each chunk in flight holds its frames, each frame = width * height * 4 bytes
        int frameSize = frameRenderer.getImageWidth() * frameRenderer.getImageHeight() * 4;
        long estimatedChunkBytes = (long) frameSize * framesPerChunk();
        long maxHeap = Runtime.getRuntime().maxMemory();
        long safeMemoryBudget = maxHeap / 2;  // Use at most half the heap for buffering
        int maxInFlight = Math.max(2, (int) (safeMemoryBudget / estimatedChunkBytes));
        int pipelineSize = Math.min(options.threadCount, maxInFlight);

        if (pipelineSize < options.threadCount) {
            out.println(String.format("Rendering: %d/%d thread(s), memory-limited (frame: %.1f MB)",
                pipelineSize, options.threadCount, frameSize / 1e6));
        } else {
            out.println(String.format("Rendering: %d thread(s), incremental (delta-optimized)",
                options.threadCount));
        }

        // Direct buffer for zero-copy writes (shared, used only by main thread)
        ByteBuffer directBuffer = ByteBuffer.allocateDirect(frameSize).order(ByteOrder.LITTLE_ENDIAN);

        // Pipeline: submit chunks, write results in order as they complete
        @SuppressWarnings("unchecked")
        Future<List<int[]>>[] pendingFutures = new Future[pipelineSize];
        int head = 0;  // Next slot to write
        int tail = 0;  // Next slot to submit
        int inFlight = 0;
        long lastProgressUpdate = startTime;

        for (StoragePath batchPath : batchPaths) {
            if (shutdownRequested.get()) break;
            if (!shouldProcessBatch(batchPath, effectiveStartTick, effectiveEndTick, options.samplingInterval)) {
                continue;
            }

            // Collect all chunks: render loop needs random-access control flow (shutdown checks, progress tracking)
            List<TickDataChunk> chunks = new ArrayList<>();
            storage.forEachChunk(batchPath, chunks::add);

            for (TickDataChunk chunk : chunks) {
                if (shutdownRequested.get()) break;
                if (chunk.getLastTick() < effectiveStartTick || chunk.getFirstTick() > effectiveEndTick) {
                    continue;
                }

                // If pipeline is full, wait for oldest chunk and write it
                if (inFlight >= pipelineSize) {
                    if (!ffmpeg.isAlive() || ffmpegDied.get()) {
                        err.println("\nffmpeg died");
                        executor.shutdownNow();
                        throw new RuntimeException("ffmpeg died");
                    }

                    writeCompletedPixels(pendingFutures[head].get(), channel, directBuffer, framesWritten);
                    head = (head + 1) % pipelineSize;
                    inFlight--;
                }

                // Submit new chunk (check shutdown to avoid RejectedExecutionException)
                if (shutdownRequested.get()) break;

                final TickDataChunk chunkToRender = chunk;
                final IVideoFrameRenderer renderer = renderers.get(tail % renderers.size());
                final long effStart = effectiveStartTick;
                final long effEnd = effectiveEndTick;
                final int sampling = options.samplingInterval;

                try {
                    pendingFutures[tail] = executor.submit(() ->
                        renderChunkPixels(chunkToRender, renderer, effStart, effEnd, sampling));
                    tail = (tail + 1) % pipelineSize;
                    inFlight++;
                } catch (java.util.concurrent.RejectedExecutionException e) {
                    // Executor was shut down between check and submit - exit gracefully
                    break;
                }

                lastProgressUpdate = updateProgress(framesWritten.get(), totalFrames, startTime, lastProgressUpdate);
            }
        }

        // Write remaining chunks in pipeline
        while (inFlight > 0 && !shutdownRequested.get()) {
            if (!ffmpeg.isAlive() || ffmpegDied.get()) {
                err.println("\nffmpeg died");
                executor.shutdownNow();
                throw new RuntimeException("ffmpeg died");
            }

            writeCompletedPixels(pendingFutures[head].get(), channel, directBuffer, framesWritten);
            head = (head + 1) % pipelineSize;
            inFlight--;
        }
    }

    /**
     * Writes completed pixel frames using zero-copy DirectByteBuffer.
     */
    private void writeCompletedPixels(List<int[]> frames, WritableByteChannel channel,
                                      ByteBuffer directBuffer, AtomicLong framesWritten) throws Exception {
        for (int[] pixelData : frames) {
            writePixelsDirect(channel, directBuffer, pixelData);
            framesWritten.incrementAndGet();
        }
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Progress reporting
    // ─────────────────────────────────────────────────────────────────────────────

    private long updateProgress(long totalWritten, long totalFrames, long startTime, long lastUpdate) {
        long currentTime = System.currentTimeMillis();
        if (currentTime - lastUpdate < 500) return lastUpdate;

        long elapsed = currentTime - startTime;
        double fps = totalWritten > 0 ? (totalWritten * 1000.0) / elapsed : 0;
        long remaining = totalFrames > 0 && fps > 0
            ? (long) (((totalFrames - totalWritten) * 1000.0) / fps) : 0;

        if (totalFrames > 0) {
            int pct = (int) ((totalWritten * 100) / totalFrames);
            int barWidth = 40;
            int filled = (int) ((totalWritten * barWidth) / totalFrames);
            StringBuilder bar = new StringBuilder("[");
            for (int i = 0; i < barWidth; i++) {
                bar.append(i < filled ? "=" : " ");
            }
            bar.append("]");
            out.print(String.format("\r%s %d%% | Frame %d/%d | %.1f fps | Elapsed: %s | ETA: %s",
                bar, pct, totalWritten, totalFrames, fps, formatTime(elapsed), formatTime(remaining)));
        } else {
            out.print(String.format("\rFrame %d | %.1f fps | Elapsed: %s",
                totalWritten, fps, formatTime(elapsed)));
        }
        out.flush();

        return currentTime;
    }

    /**
     * Formats a duration for the progress line: {@code m:ss}, or {@code h:mm:ss} from an hour on.
     *
     * @param ms the duration in milliseconds; a negative value stands for an unknown duration
     * @return the formatted duration, {@code ?} for an unknown one
     */
    public static String formatTime(long ms) {
        if (ms < 0) return "?";
        long sec = ms / 1000;
        long h = sec / 3600;
        long m = (sec % 3600) / 60;
        long s = sec % 60;
        return h > 0 ? String.format("%d:%02d:%02d", h, m, s) : String.format("%d:%02d", m, s);
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Initialization helpers
    // ─────────────────────────────────────────────────────────────────────────────

    /**
     * Checks the options that would otherwise fail late or silently.
     * <p>
     * A sampling interval below one divides by zero while computing the next sample tick, and a
     * start tick beyond the end tick yields no frames at all, which would leave an empty video
     * behind and still report success.
     *
     * @return {@code true} if rendering can proceed; otherwise a message has been written to
     *         standard error
     */
    /**
     * Checks the switches of the rendering that the engine can check before it reads anything.
     *
     * @throws RuntimeException the report of a wrong call, as {@code wrongCall} creates it, for the
     *                          first switch whose value cannot be
     */
    private void checkOptions() {
        if (options.samplingInterval < 1) {
            throw wrongCall.apply("--sampling-interval must be 1 or greater, got " + options.samplingInterval);
        }
        if (options.startTick != null && options.endTick != null && options.startTick > options.endTick) {
            throw wrongCall.apply("--from (" + options.startTick + ") must not be greater than --to ("
                    + options.endTick + ")");
        }
        if (!SUPPORTED_FORMATS.contains(options.format.toLowerCase(Locale.ROOT))) {
            throw wrongCall.apply("Unknown format '" + options.format + "' for --format; supported: "
                    + String.join(", ", SUPPORTED_FORMATS));
        }
        if (options.overlayNames != null) {
            for (String name : options.overlayNames) {
                if (!overlayClassExists(name)) {
                    throw wrongCall.apply("Unknown overlay '" + name + "' for --overlay; see --help for the names available");
                }
            }
        }
    }

    /**
     * Reports whether an overlay name resolves to a renderer class.
     *
     * @param name the name as given on the command line
     * @return {@code true} if a renderer exists for it
     */
    private boolean overlayClassExists(String name) {
        try {
            Class.forName(overlayClassName(name));
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    /**
     * Maps an overlay name to the class implementing it.
     *
     * @param name the name as given on the command line
     * @return the fully qualified renderer class name
     */
    private static String overlayClassName(String name) {
        return "org.evochora.cli.commands.video.overlay."
            + name.substring(0, 1).toUpperCase(Locale.ROOT) + name.substring(1).toLowerCase(Locale.ROOT)
            + "OverlayRenderer";
    }

    private IBatchStorageRead initializeStorage() {
        IBatchStorageRead built = storage.get();
        out.println("Using storage: " + built.getResourceName() + " (" + built.getClass().getSimpleName() + ")");
        return built;
    }

    private String resolveRunId(IBatchStorageRead storage) throws java.io.IOException {
        if (options.runId != null) return options.runId;

        out.println("No run specified, discovering latest run...");
        List<String> runIds = storage.listRunIds(java.time.Instant.EPOCH);
        if (runIds.isEmpty()) {
            err.println("No simulation runs found.");
            return null;
        }
        String runId = runIds.get(runIds.size() - 1);
        out.println("Found latest run: " + runId);
        return runId;
    }

    private EnvironmentProperties loadMetadataAndInit(IBatchStorageRead storage, String runId)
            throws java.io.IOException {
        out.println("Reading metadata...");
        java.util.Optional<StoragePath> metaPath = storage.findMetadataPath(runId);
        if (metaPath.isEmpty()) {
            err.println("Metadata not found for run: " + runId);
            return null;
        }

        SimulationMetadata metadata = storage.readMessage(metaPath.get(), SimulationMetadata.parser());
        BuildRevisionCheck.warnIfWrittenByAnotherBuild(metadata, LOGGER);
        recordingInterval = MetadataConfigHelper.getSamplingInterval(metadata);
        recordedTicksPerChunk = MetadataConfigHelper.getAccumulatedDeltaInterval(metadata)
            * MetadataConfigHelper.getSnapshotInterval(metadata)
            * MetadataConfigHelper.getChunkInterval(metadata);
        EnvironmentProperties envProps = new EnvironmentProperties(
            MetadataConfigHelper.getEnvironmentShape(metadata),
            MetadataConfigHelper.isEnvironmentToroidal(metadata));

        try {
            frameRenderer.init(envProps);
        } catch (IllegalArgumentException e) {
            // The renderer rejects a value of one of its switches
            throw wrongCall.apply(e.getMessage());
        }
        frameRenderer.setOverlays(loadOverlays(options.overlayNames));

        return envProps;
    }

    private List<IOverlayRenderer> loadOverlays(List<String> names) {
        List<IOverlayRenderer> overlays = new ArrayList<>();
        if (names == null || names.isEmpty()) return overlays;

        for (String name : names) {
            try {
                Class<?> clazz = Class.forName(overlayClassName(name));
                overlays.add((IOverlayRenderer) clazz.getDeclaredConstructor().newInstance());
            } catch (ReflectiveOperationException e) {
                // The name was checked before rendering started, so this is a fault in the renderer
                // itself rather than a mistyped option.
                throw new IllegalStateException("Overlay '" + name + "' could not be instantiated", e);
            }
        }
        return overlays;
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Batch scanning
    // ─────────────────────────────────────────────────────────────────────────────

    private static class BatchScanResult {
        final List<StoragePath> batchPaths;
        final long minTick;
        final long maxTick;

        BatchScanResult(List<StoragePath> batchPaths, long minTick, long maxTick) {
            this.batchPaths = batchPaths;
            this.minTick = minTick;
            this.maxTick = maxTick;
        }
    }

    private BatchScanResult scanBatchFiles(IBatchStorageRead storage, String runId)
            throws java.io.IOException {
        out.print("Scanning batch files... ");

        List<StoragePath> paths = new ArrayList<>();
        long minTick = Long.MAX_VALUE;
        long maxTick = -1;

        String token = null;
        do {
            BatchFileListResult result = storage.listBatchFiles(runId + "/raw/", token, 1000);
            for (StoragePath path : result.getFilenames()) {
                paths.add(path);

                // Parse tick range from filename
                String filename = path.asString();
                int batchIdx = filename.lastIndexOf("/batch_");
                if (batchIdx >= 0) {
                    String batchName = filename.substring(batchIdx + 7);
                    int underscore = batchName.indexOf('_');
                    int dot = batchName.indexOf(".pb");
                    if (underscore > 0 && dot > underscore) {
                        try {
                            long start = Long.parseLong(batchName.substring(0, underscore));
                            long end = Long.parseLong(batchName.substring(underscore + 1, dot));
                            if (start < minTick) minTick = start;
                            if (end > maxTick) maxTick = end;
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }
            token = result.getNextContinuationToken();
        } while (token != null);

        out.println(String.format("%d files found, tick range: %d-%d",
            paths.size(), minTick < Long.MAX_VALUE ? minTick : 0, maxTick));

        return new BatchScanResult(paths, minTick, maxTick);
    }

    /**
     * Works out how many frames the video will have, from the tick range the batch files cover.
     * <p>
     * Without sampling every recorded tick becomes a frame, and the run records only every
     * {@link #recordingInterval}-th tick. With sampling every sample tick inside a recorded chunk
     * becomes a frame, so the count can be too high by the sample ticks that fall between the
     * last recorded tick of one chunk and the first of the next.
     */
    private long calculateTotalFrames(BatchScanResult scan, long effectiveStart, long effectiveEnd) {
        if (scan.maxTick < 0) return 0;

        long actualMin = Math.max(scan.minTick < Long.MAX_VALUE ? scan.minTick : 0, effectiveStart);
        long actualMax = Math.min(scan.maxTick, effectiveEnd);
        if (actualMax < actualMin) return 0;

        int frameStep = options.samplingInterval == 1 ? recordingInterval : options.samplingInterval;
        long firstRenderable = ceilToMultiple(actualMin, frameStep);
        if (firstRenderable > actualMax) return 0;

        return ((actualMax - firstRenderable) / frameStep) + 1;
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // FFmpeg management
    // ─────────────────────────────────────────────────────────────────────────────

    private File resolveOutputFile(String format) {
        File file = options.outputFile;
        String path = file.getPath();

        if (path.startsWith("~/") || path.equals("~")) {
            path = path.replaceFirst("^~", System.getProperty("user.home"));
            file = new File(path);
        } else if (!file.isAbsolute()) {
            file = file.getAbsoluteFile();
        }
        return withExtension(file, format);
    }

    /**
     * Gives the output file the extension belonging to the chosen format.
     * <p>
     * A name already ending in that extension is left alone. One ending in a different video
     * extension has it replaced, so that changing only {@code --format} does not produce a name
     * carrying two of them. Any other name, and one without an extension, gets it appended.
     *
     * @param file   the output file as given on the command line, path already resolved
     * @param format the format the video is written in, lower case
     * @return the file the video is written to
     */
    static File withExtension(File file, String format) {
        String name = file.getName();
        int lastDot = name.lastIndexOf('.');
        String extension = lastDot > 0 ? name.substring(lastDot + 1).toLowerCase(Locale.ROOT) : "";

        if (extension.equals(format)) {
            return file;
        }
        String stem = SUPPORTED_FORMATS.contains(extension) ? name.substring(0, lastDot) : name;
        return new File(file.getParentFile(), stem + "." + format);
    }

    private Process startFfmpeg(File outputFile, String format) {
        int width = frameRenderer.getImageWidth();
        int height = frameRenderer.getImageHeight();

        List<String> args = new ArrayList<>();
        args.add("ffmpeg");
        args.add("-y");
        args.add("-f"); args.add("rawvideo");
        args.add("-vcodec"); args.add("rawvideo");
        args.add("-s"); args.add(width + "x" + height);
        args.add("-pix_fmt"); args.add("bgr0");
        args.add("-r"); args.add(String.valueOf(options.fps));
        args.add("-i"); args.add("-");

        switch (format) {
            case "mp4":
                args.add("-c:v"); args.add("libx264");
                args.add("-preset"); args.add(options.preset);
                args.add("-crf"); args.add(String.valueOf(options.crf));
                args.add("-movflags"); args.add("+frag_keyframe+empty_moov");
                break;
            case "webm":
                args.add("-c:v"); args.add("libvpx-vp9");
                args.add("-crf"); args.add("10");
                args.add("-b:v"); args.add("0");
                break;
            default:
                args.add("-c:v"); args.add("libx264");
                args.add("-preset"); args.add(options.preset);
                args.add("-crf"); args.add(String.valueOf(options.crf));
                break;
        }
        args.add("-pix_fmt"); args.add("yuv420p");
        args.add(outputFile.getAbsolutePath());

        try {
            ProcessBuilder pb = new ProcessBuilder(args);
            pb.redirectErrorStream(true);
            return pb.start();
        } catch (Exception e) {
            err.println("Failed to start ffmpeg: " + e.getMessage());
            return null;
        }
    }

    private Thread startFfmpegOutputReader(Process ffmpeg, AtomicBoolean ffmpegDied) {
        Thread reader = new Thread(() -> {
            try (java.io.InputStream stream = ffmpeg.getInputStream()) {
                byte[] buffer = new byte[1024];
                int bytesRead;
                while ((bytesRead = stream.read(buffer)) != -1) {
                    if (options.verbose) {
                        err.print("[ffmpeg] " + new String(buffer, 0, bytesRead));
                        err.flush();
                    }
                }
            } catch (Exception e) {
                if (!ffmpeg.isAlive()) ffmpegDied.set(true);
            }
        }, "ffmpeg-output-reader");
        reader.setDaemon(true);
        reader.start();
        return reader;
    }

    private Thread createShutdownHook(AtomicBoolean shutdownRequested, ExecutorService executor) {
        return new Thread(() -> {
            out.println("\n\nShutdown requested...");
            shutdownRequested.set(true);
            if (executor != null) executor.shutdownNow();
        }, "video-shutdown-hook");
    }

    private void removeShutdownHook(Thread hook) {
        if (hook == null) return;
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException ignored) {}
    }
}
