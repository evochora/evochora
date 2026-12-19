package org.evochora.cli.commands.video;

import org.evochora.cli.commands.AbstractCommandGroup;
import org.evochora.cli.commands.CliResourceFactory;
import org.evochora.cli.commands.video.frame.DensityMapRenderer;
import org.evochora.cli.commands.video.frame.ExactFrameRenderer;
import org.evochora.cli.commands.video.frame.LineageRenderer;
import org.evochora.cli.commands.video.frame.MinimapFrameRenderer;
import org.evochora.cli.commands.video.frame.descent.DescentRenderer;
import org.evochora.cli.spi.ICommandContext;
import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;

import picocli.CommandLine.Command;

/**
 * Container command for video rendering subcommands.
 * <p>
 * This command groups all video frame renderers as subcommands.
 * Each renderer (exact, minimap, etc.) handles its own CLI options
 * and rendering logic via the {@link org.evochora.cli.commands.video.VideoRenderEngine}, and reads
 * the run from the storage this command builds from its options (see
 * {@link RenderVideoCommandOptions}). Without a renderer, the command reports the missing
 * subcommand with its usage and exit code 2.
 * <p>
 * <strong>Usage:</strong>
 * <pre>
 *   evochora video exact --scale 4 --overlay info -o video.mkv
 *   evochora video minimap --scale 0.3 -o minimap.mkv
 * </pre>
 */
@Command(name = "video", description = "Renders a simulation run to a video file using ffmpeg. "
    + "Defaults to MKV for resilience against interruptions.",
    mixinStandardHelpOptions = true,
    subcommands = {
        ExactFrameRenderer.class,
        MinimapFrameRenderer.class,
        DensityMapRenderer.class,
        LineageRenderer.class,
        DescentRenderer.class
    })
public class RenderVideoCommand extends AbstractCommandGroup<RenderVideoCommandOptions> {

    /**
     * Creates the command and reads its options.
     *
     * @param context the context of the command, from which its options are read
     * @throws org.evochora.cli.spi.CommandConfigurationException if the options cannot be read
     */
    public RenderVideoCommand(ICommandContext context) {
        super(context, RenderVideoCommandOptions::fromConfig);
    }

    /**
     * Builds the storage of the given name from its definition in the option {@code resources}.
     *
     * @param storageName the name of the storage, an entry of the option {@code resources}
     * @return the storage, named as it is configured
     * @throws IllegalArgumentException if the option {@code resources} defines no storage of that
     *                                  name; the message names it
     * @throws RuntimeException if the storage cannot be built
     */
    IBatchStorageRead storage(String storageName) {
        return CliResourceFactory.createNamed(storageName, IBatchStorageRead.class, options().resources());
    }
}
