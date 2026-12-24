package org.evochora.cli.spi;

import java.util.concurrent.Callable;

/**
 * A command of the command line, such as {@code node} or {@code compile}.
 * <p>
 * The contract of a command:
 * <ul>
 *   <li>Its class is named by an entry under {@code commandline.commands} of the configuration, as
 *       {@code class-name}; the entry's {@code settings} are what the command reads.</li>
 *   <li>It has a public constructor that takes one {@link ICommandContext}, through which it
 *       receives its settings and nothing else of the configuration. A fault in its settings is
 *       reported by a {@link CommandConfigurationException} from that constructor, so that it is
 *       found when the command line starts.</li>
 *   <li>It describes its switches, its subcommands and its help with the annotations of PicoCLI.</li>
 *   <li>The name it is called by is the name of its entry, whatever name its annotation gives.</li>
 *   <li>It returns exit code 0 when it was carried out, 1 when it failed, and 2 when it was called
 *       wrongly.</li>
 * </ul>
 */
public interface ICommand extends Callable<Integer> {

    /**
     * Carries the command out.
     *
     * @return the exit code: 0 when the command was carried out, 1 when it failed, 2 when it was
     *         called wrongly
     * @throws CommandConfigurationException if the command finds a fault in its configuration while
     *                                       it is carried out
     * @throws Exception if the command fails for a cause it does not know
     */
    @Override
    Integer call() throws Exception;
}
