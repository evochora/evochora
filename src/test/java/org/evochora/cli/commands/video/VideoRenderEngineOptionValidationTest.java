package org.evochora.cli.commands.video;

import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Checks that the render options which would otherwise fail late are rejected up front.
 * <p>
 * The validation runs before the storage is touched, so these cases need no
 * simulation data and no renderer.
 */
@Tag("unit")
class VideoRenderEngineOptionValidationTest {

    /**
     * Options as picocli would hand them over: the defaults declared on the annotations are applied
     * when the command line is parsed, not when the object is built directly.
     *
     * @return options that pass validation unless a test changes one of them
     */
    private VideoRenderOptions defaultOptions() {
        VideoRenderOptions options = new VideoRenderOptions();
        options.samplingInterval = 1;
        options.format = "mkv";
        return options;
    }

    /** Fails the test: the options are validated before the storage is asked for. */
    private static IBatchStorageRead noStorage() {
        throw new AssertionError("the storage was asked for before the options were validated");
    }

    /** Ends the run where the options have passed validation and the storage is asked for. */
    private static IBatchStorageRead storageReached() {
        throw new IllegalStateException("the options passed validation");
    }

    /** The report of a wrong call in these tests, as the subcommand that runs the engine would throw it. */
    private static final class WrongCall extends RuntimeException {
        private static final long serialVersionUID = 1L;

        WrongCall(String message) {
            super(message);
        }
    }

    /** Runs the engine on options it has to reject, and returns what it reports as the wrong call. */
    private String executeAndCaptureError(VideoRenderOptions options) {
        Throwable thrown = catchThrowable(() -> engine(options, VideoRenderEngineOptionValidationTest::noStorage).execute());
        assertThat(thrown).isInstanceOf(WrongCall.class);
        return thrown.getMessage();
    }

    /** Runs the engine on options it has to accept, up to where it asks for the storage, and returns its error output. */
    private String executeUpToTheStorage(VideoRenderOptions options, String described) {
        StringWriter captured = new StringWriter();
        Throwable thrown = catchThrowable(() -> new VideoRenderEngine(options, null,
            VideoRenderEngineOptionValidationTest::storageReached, new PrintWriter(new StringWriter()),
            new PrintWriter(captured), WrongCall::new).execute());
        assertThat(thrown).as(described).isInstanceOf(IllegalStateException.class).hasMessage("the options passed validation");
        return captured.toString();
    }

    private static VideoRenderEngine engine(VideoRenderOptions options,
                                            java.util.function.Supplier<IBatchStorageRead> storage) {
        return new VideoRenderEngine(options, null, storage, new PrintWriter(new StringWriter()),
            new PrintWriter(new StringWriter()), WrongCall::new);
    }

    @Test
    void samplingIntervalOfZeroIsRejectedInsteadOfDividingByZero() throws Exception {
        VideoRenderOptions options = defaultOptions();
        options.samplingInterval = 0;

        assertThat(executeAndCaptureError(options)).contains("--sampling-interval");
    }

    @Test
    void negativeSamplingIntervalIsRejected() throws Exception {
        VideoRenderOptions options = defaultOptions();
        options.samplingInterval = -5;

        assertThat(executeAndCaptureError(options)).contains("--sampling-interval");
    }

    @Test
    void startTickBeyondEndTickIsRejectedInsteadOfRenderingNothing() throws Exception {
        VideoRenderOptions options = defaultOptions();
        options.startTick = 500L;
        options.endTick = 100L;

        String error = executeAndCaptureError(options);
        assertThat(error).contains("--from").contains("--to");
    }

    @Test
    void unknownOverlayNameIsRejectedInsteadOfBeingSkipped() throws Exception {
        VideoRenderOptions options = defaultOptions();
        options.overlayNames = java.util.List.of("info", "typo");

        String error = executeAndCaptureError(options);
        assertThat(error).contains("typo").contains("--overlay");
    }

    @Test
    void everyDocumentedOverlayNameResolves() throws Exception {
        for (String name : java.util.List.of("info", "diversity", "graph", "logo")) {
            VideoRenderOptions options = defaultOptions();
            options.overlayNames = java.util.List.of(name);

            String captured = executeUpToTheStorage(options, String.valueOf(options.format) + " " + options.overlayNames);
            assertThat(captured).as("overlay %s", name).doesNotContain("Unknown overlay");
        }
    }

    @Test
    void unknownFormatIsRejectedInsteadOfFallingBackSilently() throws Exception {
        VideoRenderOptions options = defaultOptions();
        options.format = "mp5";

        String error = executeAndCaptureError(options);
        assertThat(error).contains("mp5").contains("--format");
    }

    @Test
    void everyDocumentedFormatIsAccepted() throws Exception {
        for (String format : java.util.List.of("mkv", "mp4", "avi", "mov", "webm")) {
            VideoRenderOptions options = defaultOptions();
            options.format = format;

            String captured = executeUpToTheStorage(options, String.valueOf(options.format) + " " + options.overlayNames);
            assertThat(captured).as("format %s", format).doesNotContain("Unknown format");
        }
    }

    @Test
    void startTickEqualToEndTickIsAccepted() throws Exception {
        VideoRenderOptions options = defaultOptions();
        options.startTick = 100L;
        options.endTick = 100L;

        // Passes validation and stops where the storage is asked for, not because of the range.
        String captured = executeUpToTheStorage(options, String.valueOf(options.format) + " " + options.overlayNames);
        assertThat(captured).doesNotContain("--from");
    }
}
