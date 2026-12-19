package org.evochora.cli.commands.node;


import org.evochora.cli.commands.AbstractSubcommand;
import org.evochora.cli.commands.CliResourceFactory;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import com.typesafe.config.ConfigUtil;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * The {@code node resume} subcommand: takes a run up again where it was interrupted and continues
 * it under its own ID, with the recording intervals it was written with.
 * <p>
 * The command names the run to the whole node: the simulation engine restores the run's latest
 * checkpoint, and the indexers work on that same run instead of waiting for a new one to appear.
 * Without {@code --run} the newest run in storage is taken.
 */
@Command(
    name = "resume",
    description = "Continues a simulation run from its latest checkpoint",
    mixinStandardHelpOptions = true
)
public class NodeResumeCommand extends AbstractSubcommand<NodeCommand, NodeCommandOptions> {

    @Option(
        names = {"-r", "--run"},
        description = "Run ID to continue (default: the newest run in storage)"
    )
    private String runId;

    @Option(
        names = {"-s", "--storage"},
        description = "Storage resource the run is read from (default: the option storage of the command)"
    )
    private String storageName;

    @Override
    public Integer call() {
        final NodeCommandOptions options = options();
        if (storageName != null && !CliResourceFactory.isDefined(storageName, options.resources())) {
            throw wrongCall("--storage: " + CliResourceFactory.unknownResource(storageName, options.resources()));
        }
        final String storage = storageName != null ? storageName : options.storage();

        final String targetRunId;
        try {
            targetRunId = runId != null
                ? RunLookup.existing(options.resources(), storage, runId)
                : RunLookup.newest(options.resources(), storage);
        } catch (Exception e) {
            err().println(e.getMessage());
            return 1;
        }

        NodeLauncher.start(command(), optionsWith(overrides(targetRunId, storage)).node());
        return NodeLauncher.awaitShutdown();
    }

    /**
     * Builds the configuration layer that turns a node start into the continuation of a run.
     * <p>
     * {@code shared.runId} names the run for the whole node — the engine's
     * {@code resume.runId} is a substitution of it, and every indexer inherits it as the run to
     * index. {@code pipeline.startup.auto-start} makes the node's service manager start the services rather
     * than wait for the pipeline API, and {@code resume.enabled} tells the engine to restore a
     * checkpoint instead of seeding a new world.
     *
     * @param targetRunId the run to continue
     * @param storage     the storage the run was looked up in, which the engine restores it from
     * @return an unresolved configuration to be placed above every other source
     */
    Config overrides(final String targetRunId, final String storage) {
        return ConfigFactory.parseString("""
            shared.runId = %s
            pipeline.startup.auto-start = true
            pipeline.services."simulation-engine".options.resume.enabled = true
            pipeline.services."simulation-engine".resources.resumeStorage = %s
            """.formatted(ConfigUtil.quoteString(targetRunId), ConfigUtil.quoteString("storage-read:" + storage)));
    }
}
