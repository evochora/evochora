package org.evochora.cli.commands.cleanup;

import org.evochora.cli.commands.AbstractCommand;
import org.evochora.cli.commands.cleanup.CleanupService.CleanupResult;
import org.evochora.cli.spi.ICommandContext;

import picocli.CommandLine.ArgGroup;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * CLI command to clean up simulation runs from storage, database, topics and analytics.
 * <p>
 * Supports glob patterns to specify which runs to keep or delete.
 * Default mode is dry-run (preview only), use --force to execute deletion.
 * <p>
 * Its settings name the resources of the pipeline, the data directory and the database; see
 * {@link CleanupCommandSettings}.
 */
@Command(
    name = "cleanup",
    description = "Clean up simulation runs from storage, database, topics and analytics (all four unless --storage, "
        + "--database, --topics or --analytics is given)",
    mixinStandardHelpOptions = true
)
public class CleanupCommand extends AbstractCommand<CleanupCommandSettings> {

    /**
     * Creates the command and reads its settings.
     *
     * @param context the context of the command, from which its settings are read
     * @throws org.evochora.cli.spi.CommandConfigurationException if the settings cannot be read
     */
    public CleanupCommand(ICommandContext context) {
        super(context, CleanupCommandSettings::fromConfig);
    }

    /**
     * Mutually exclusive pattern options: either --keep or --delete, but not both.
     */
    static class PatternOptions {
        @Option(
            names = {"--keep"},
            description = "Glob pattern for runs to KEEP (delete all others); this or --delete is required"
        )
        String keepPattern;

        @Option(
            names = {"--delete"},
            description = "Glob pattern for runs to DELETE (keep all others); this or --keep is required"
        )
        String deletePattern;
    }

    @ArgGroup(exclusive = true, multiplicity = "0..1")
    PatternOptions patternOptions;

    @Option(
        names = {"--storage"},
        description = "Target storage directories"
    )
    private boolean targetStorage;

    @Option(
        names = {"--database"},
        description = "Target database schemas"
    )
    private boolean targetDatabase;

    @Option(
        names = {"--topics"},
        description = "Target Artemis topics/queues"
    )
    private boolean targetTopics;

    @Option(
        names = {"--analytics"},
        description = "Target analytics data"
    )
    private boolean targetAnalytics;

    @Option(
        names = {"--force"},
        description = "Execute deletion and compaction (default: dry-run preview only)"
    )
    private boolean force;

    @Option(
        names = {"--compact"},
        description = "Compact H2 database to reclaim disk space (only works when no other connections are active); can be given alone"
    )
    private boolean compact;

    @Override
    public Integer call() {
        var out = out();
        var err = err();

        // Without a pattern only --compact can be carried out
        if (patternOptions == null && !compact) {
            throw wrongCall("Either --keep or --delete pattern is required, or use --compact alone.");
        }

        try {
            var settings = settings();
            var service = new CleanupService(settings.resources(), settings.definitions(), settings.storage(),
                owner() + ", setting '" + CleanupCommandSettings.STORAGE + "'", settings.dataDirectory(), settings.database());

            // Handle --compact only mode (no pattern specified)
            if (patternOptions == null) {
                return executeCompactOnly(service, out, err);
            }

            // Determine targets (default: all if none specified)
            boolean allTargets = !targetStorage && !targetDatabase && !targetTopics && !targetAnalytics;
            boolean doStorage = allTargets || targetStorage;
            boolean doDatabase = allTargets || targetDatabase;
            boolean doTopics = allTargets || targetTopics;
            boolean doAnalytics = allTargets || targetAnalytics;

            // Determine pattern mode
            boolean keepMode = patternOptions.keepPattern != null;
            String pattern = keepMode ? patternOptions.keepPattern : patternOptions.deletePattern;

            // Header
            if (force) {
                out.println("\n=== Cleanup Execution ===");
            } else {
                out.println("\n=== Cleanup Preview (dry-run mode, use --force to execute) ===");
            }
            out.printf("Pattern: %s runs matching \"%s\"%n%n", keepMode ? "KEEP" : "DELETE", pattern);

            CleanupResult result = service.cleanup(
                pattern,
                keepMode,
                doStorage,
                doDatabase,
                doTopics,
                doAnalytics,
                force,
                out
            );

            // Summary
            out.println("=== Summary ===");

            int totalToDelete = 0;

            if (result.storage() != null) {
                out.printf("Storage:   %d kept, %d %s%n",
                    result.storage().kept(),
                    result.storage().deleted(),
                    force ? "deleted" : "to delete");
                totalToDelete += result.storage().deleted();
            }
            if (result.database() != null) {
                out.printf("Database:  %d kept, %d %s%n",
                    result.database().kept(),
                    result.database().deleted(),
                    force ? "deleted" : "to delete");
                totalToDelete += result.database().deleted();
            }
            if (result.topics() != null) {
                out.printf("Topics:    %d kept, %d %s%n",
                    result.topics().kept(),
                    result.topics().deleted(),
                    force ? "deleted" : "to delete");
                totalToDelete += result.topics().deleted();
            }
            if (result.analytics() != null) {
                if (result.analytics().isEmpty()) {
                    out.printf("Analytics: 0 kept, 0 %s%n", force ? "deleted" : "to delete");
                }
                // One analytics resource is the normal case; several are told apart by their names
                boolean several = result.analytics().size() > 1;
                for (var resource : result.analytics().entrySet()) {
                    out.printf("%s %d kept, %d %s%n",
                        several ? "Analytics (" + resource.getKey() + "):" : "Analytics:",
                        resource.getValue().kept(),
                        resource.getValue().deleted(),
                        force ? "deleted" : "to delete");
                    totalToDelete += resource.getValue().deleted();
                }
            }

            if (!force && totalToDelete > 0) {
                out.println("\nRun with --force to execute deletion.");
            }

            // Attempt database compaction only when explicitly requested, and like deletion only with --force
            if (compact && !doDatabase) {
                out.println();
                out.println("--compact skipped: the database is not among the targets.");
            } else if (compact && !force) {
                out.println();
                out.println("Would compact the database. Run with --force to compact it.");
            } else if (compact) {
                out.println();
                attemptCompaction(service, out, true);
            } else if (force && doDatabase && result.database() != null && result.database().deleted() > 0) {
                // Hint about compaction when deletions occurred
                out.println();
                out.println("Tip: Run 'cleanup --compact --force' to reclaim disk space.");
            }

            return 0;

        } catch (Exception e) {
            err.println("Error: " + e.getMessage());
            return 1;
        }
    }

    /**
     * Executes compaction only (no cleanup), used when --compact is specified without a pattern.
     */
    private Integer executeCompactOnly(CleanupService service, java.io.PrintWriter out, java.io.PrintWriter err) {
        out.println("\n=== Database Compaction ===");
        if (!force) {
            out.println("Would compact the database. Run with --force to compact it.");
            return 0;
        }
        CompactionResult result = service.compactDatabase();

        if (result.success()) {
            out.println(result.message());
            return 0;
        } else {
            err.println("Warning: " + result.message());
            return 1;
        }
    }

    /**
     * Attempts database compaction and prints appropriate messages.
     *
     * @param service the cleanup service
     * @param out output writer
     * @param explicit whether compaction was explicitly requested via --compact
     */
    private void attemptCompaction(CleanupService service, java.io.PrintWriter out, boolean explicit) {
        out.println("Compacting database...");
        CompactionResult result = service.compactDatabase();

        if (result.success()) {
            out.println(result.message());
        } else {
            if (explicit) {
                out.println("Warning: " + result.message());
            } else {
                out.println("Warning: " + result.message());
                out.println("Run 'cleanup --compact --force' later to reclaim disk space.");
            }
        }
    }
}
