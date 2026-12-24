package org.evochora.cli.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.List;

import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link CommandDefinition} builds a command with its context, and how a class that cannot
 * be used and a constructor that fails are reported.
 */
@Tag("unit")
class CommandDefinitionTest {

    /** A command that keeps the context it was built with. */
    public static class RecordingCommand implements ICommand {
        final ICommandContext context;

        public RecordingCommand(ICommandContext context) {
            this.context = context;
        }

        @Override
        public Integer call() {
            throw new UnsupportedOperationException("the definition does not carry a command out");
        }
    }

    /** A command whose construction fails with what its context throws when it is asked for its name. */
    public static class ConstructionFailingCommand extends RecordingCommand {
        public ConstructionFailingCommand(ICommandContext context) {
            super(context);
            context.name();
        }
    }

    /** A command without the constructor that takes an {@link ICommandContext}. */
    public static class CommandWithoutConstructor extends RecordingCommand {
        public CommandWithoutConstructor() {
            super(null);
        }
    }

    private final ICommandContext context = mock(ICommandContext.class);

    private static CommandDefinition definition(String className) {
        ConfigReader reader = ConfigReader.namedWithoutKeyCheck("Command line", ConfigFactory.parseString("""
            commands.inspect { class-name = "%s", settings { storage = s } }
            """.formatted(className)));
        return new CommandDefinition("inspect", CommandDefinition.Settings.readAll(reader, "commands").get("inspect"));
    }

    @Test
    void givesItsNameAndItsSettingsAsTheyStand() {
        CommandDefinition definition = definition(RecordingCommand.class.getName());

        assertThat(definition.name()).isEqualTo("inspect");
        assertThat(definition.settings()).isEqualTo(ConfigFactory.parseString("storage = s"));
    }

    @Test
    void buildsTheCommandWithItsContext() {
        assertThat(definition(RecordingCommand.class.getName()).build(context))
            .isInstanceOfSatisfying(RecordingCommand.class, built -> assertThat(built.context).isSameAs(context));
    }

    @Test
    void aClassThatCannotBeUsedIsAFaultOfTheClassName() {
        assertThatThrownBy(() -> definition("org.example.Missing").build(context))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessage("Command 'inspect': setting 'class-name' names 'org.example.Missing', which is not found");
        assertThatThrownBy(() -> definition("java.lang.String").build(context))
            .isInstanceOf(CommandConfigurationException.class)
            .hasMessage("Command 'inspect': setting 'class-name' names 'java.lang.String', which does not implement "
                + ICommand.class.getName());
    }

    @Test
    void aClassWithoutTheConstructorOfACommandIsADefectOfTheClassAndNoFaultOfTheEntry() {
        assertThatThrownBy(() -> definition(CommandWithoutConstructor.class.getName()).build(context))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("Cannot construct the command class " + CommandWithoutConstructor.class.getName())
            .hasCauseInstanceOf(NoSuchMethodException.class);
    }

    @Test
    void anUncheckedExceptionOfTheConstructorIsPassedOnAsItIs() {
        for (RuntimeException thrown : List.of(new CommandConfigurationException("test-induced fault"),
                new IllegalArgumentException("test-induced defect"))) {
            assertThatThrownBy(() -> buildFailingWith(thrown)).isSameAs(thrown);
        }
    }

    @Test
    void anErrorOrACheckedExceptionOfTheConstructorIsTheCause() {
        for (Throwable thrown : List.of(new LinkageError("test-induced error"), new IOException("test-induced failure"))) {
            assertThatThrownBy(() -> buildFailingWith(thrown))
                .isExactlyInstanceOf(IllegalStateException.class)
                .hasMessage("Cannot construct the command class " + ConstructionFailingCommand.class.getName())
                .cause().isSameAs(thrown);
        }
    }

    private void buildFailingWith(Throwable thrown) {
        ICommandContext failing = mock(ICommandContext.class);
        when(failing.name()).thenAnswer(call -> {
            throw thrown;
        });
        definition(ConstructionFailingCommand.class.getName()).build(failing);
    }
}
