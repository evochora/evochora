package org.evochora.cli.commands.node;

import java.util.Set;

import org.evochora.cli.commands.AbstractSubcommand;
import org.evochora.datapipeline.api.resources.ResourceBuildException;
import org.evochora.datapipeline.api.resources.ResourceDefinition;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * The {@code node fork} subcommand: records a window of an existing run again as a new run, so a
 * stretch that was written coarsely can be written densely.
 * <p>
 * The simulation engine restores the parent run's checkpoint that holds the first tick of the
 * window and replays it; the recording intervals come from the current configuration, which
 * {@code --profile} and {@code --sampling-interval} select from the command line. The new run gets an ID of
 * its own, which the indexers find because nothing pins them to the parent.
 */
@Command(
    name = "fork",
    description = "Records a tick window of a run again as a new run",
    mixinStandardHelpOptions = true
)
public class NodeForkCommand extends AbstractSubcommand<NodeCommand, NodeCommandSettings> {

    @Option(
        names = {"-r", "--run"},
        description = "Run ID to fork from (default: the newest run in storage)"
    )
    private String runId;

    @Option(
        names = "--from",
        required = true,
        paramLabel = "<tick>",
        description = "First tick that must be recorded"
    )
    private long fromTick;

    @Option(
        names = "--to",
        required = true,
        paramLabel = "<tick>",
        description = "Last tick that must be recorded"
    )
    private long toTick;

    @Option(
        names = {"-p", "--profile"},
        paramLabel = "<name>",
        description = "Recording profile the fork is recorded with (default: the configured one)"
    )
    private String profile;

    @Option(
        names = "--sampling-interval",
        paramLabel = "<n>",
        description = "Ticks between two recorded ticks, in place of the profile's"
    )
    private Integer samplingInterval;

    @Option(
        names = {"-s", "--storage"},
        description = "Storage resource the run is read from (default: the setting storage of the command)"
    )
    private String storageName;

    @Override
    public Integer call() {
        final String rangeError = rangeError();
        if (rangeError != null) {
            throw wrongCall(rangeError);
        }

        final NodeCommandSettings settings = settings();
        final String profileError = profileError(settings.profiles());
        if (profileError != null) {
            throw wrongCall(profileError);
        }

        final ResourceDefinition storage = storageName == null ? settings.storage()
            : settings.resources().definition(storageName)
                .orElseThrow(() -> wrongCall("--storage: " + settings.resources().unknown(storageName)));

        final String parentRunId;
        try {
            parentRunId = runId != null
                ? RunLookup.existing(storage, runId)
                : RunLookup.newest(storage);
        } catch (ResourceBuildException e) {
            err().println((storageName == null ? owner() + ", setting '" + NodeCommandSettings.STORAGE + "': " : "--storage: ")
                + e.getMessage());
            return 1;
        } catch (Exception e) {
            err().println(e.getMessage());
            return 1;
        }

        return NodeLauncher.run(command(), settingsWith(overrides(parentRunId, storage.name())).node());
    }

    /**
     * Checks the tick window and the sampling the command line asks for.
     *
     * @return what is wrong with them, or {@code null} when the window is a window at all and the
     *         sampling, if given, records at least every tick
     */
    String rangeError() {
        if (fromTick < 0) {
            return "--from must not be negative, but is " + fromTick + ".";
        }
        if (toTick < fromTick) {
            return "--to must not lie before --from, but is " + toTick
                + " while --from is " + fromTick + ".";
        }
        if (samplingInterval != null && samplingInterval < 1) {
            return "--sampling-interval must be at least 1, but is " + samplingInterval + ".";
        }
        return null;
    }

    /**
     * Checks the recording profile the command line asks for against the profiles of the command's
     * setting {@code profiles}, so that a mistyped name is reported before a node is built rather
     * than as a failed substitution.
     *
     * @param profiles the recording profiles, keyed by their names
     * @return what is wrong with the profile, or {@code null} when none was asked for or it exists
     */
    String profileError(final Config profiles) {
        final Set<String> names = profiles.root().keySet();
        if (profile == null || names.contains(profile)) {
            return null;
        }
        return "Unknown recording profile '" + profile + "'. Configured profiles: "
            + String.join(", ", names) + ".";
    }

    /**
     * Builds the configuration layer that turns a node start into a fork of a run.
     * <p>
     * The parent run is named to the simulation engine alone, as {@code resume.run-id}, and not as
     * {@code shared.run-id}: the fork is written under a new ID, and an indexer pinned to the
     * parent would never see it. {@code resume.fork} carries the window, and
     * {@code pipeline.startup.auto-start} makes the node's service manager start the services.
     * <p>
     * A profile is set as the substitution {@code ${shared.presets.recordings.<name>}} of
     * {@code shared.run.recording}, which resolves against the recording profiles of the
     * configuration below this layer, and a sampling interval is merged over the
     * object that substitution stands for — both in one document, so that the more specific value
     * wins however the profile is composed.
     *
     * @param parentRunId the run the window is taken from
     * @param storage     the storage the run was looked up in, which the engine restores it from
     * @return an unresolved configuration to be placed above every other source
     */
    Config overrides(final String parentRunId, final String storage) {
        final StringBuilder document = new StringBuilder()
            .append("pipeline.startup.auto-start = true\n")
            .append("pipeline.services.\"simulation-engine\".resources.resume-storage = ")
            .append(ConfigUtil.quoteString("storage-read:" + storage)).append("\n")
            .append("pipeline.services.\"simulation-engine\".settings.resume {\n")
            .append("  enabled = true\n")
            .append("  run-id = ").append(ConfigUtil.quoteString(parentRunId)).append("\n")
            .append("  fork {\n")
            .append("    from-tick = ").append(fromTick).append("\n")
            .append("    to-tick = ").append(toTick).append("\n")
            .append("  }\n")
            .append("}\n");
        if (profile != null) {
            document.append("shared.run.recording = ${shared.presets.recordings.")
                .append(ConfigUtil.quoteString(profile)).append("}\n");
        }
        if (samplingInterval != null) {
            document.append("shared.run.recording.sampling-interval = ").append(samplingInterval).append("\n");
        }
        return ConfigFactory.parseString(document.toString());
    }
}
