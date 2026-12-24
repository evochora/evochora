package org.evochora.cli;

import org.evochora.cli.spi.ICommand;
import org.evochora.cli.spi.ICommandContext;

import picocli.CommandLine.Command;

/**
 * A command of the tests of the command line whose constructor fails with an {@link
 * IllegalArgumentException} for a defect of its own, which is no fault of the configuration.
 */
@Command(name = "defective")
public class DefectiveCommand implements ICommand {

    /** The message of the defect. */
    static final String DEFECT = "test-induced defect of the constructor";

    /**
     * Fails.
     *
     * @param context the context of the command, not used
     * @throws IllegalArgumentException always
     */
    public DefectiveCommand(ICommandContext context) {
        throw new IllegalArgumentException(DEFECT);
    }

    @Override
    public Integer call() {
        throw new UnsupportedOperationException("the command cannot be built");
    }
}
