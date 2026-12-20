package org.evochora.compiler.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.util.List;

import org.evochora.compiler.Compiler;
import org.evochora.compiler.CompilerTestBase;
import org.evochora.runtime.isa.Instruction;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests that a {@link CompilationException} offers the errors one by one beside its message: every
 * error of a compilation that fails on its diagnostics, each with its place and without a level
 * marker, and the one message where it is thrown anywhere else.
 */
@Tag("unit")
class CompilationExceptionTest extends CompilerTestBase {

    @Test
    void aCompilationThatFailsOnItsDiagnosticsOffersEachOfItsErrors() {
        Instruction.init();
        List<String> lines = List.of("LBL:", "SETV %DR0 LBL", "PUSV LBL");

        CompilationException failure = catchThrowableOfType(CompilationException.class,
            () -> new Compiler().compile(lines, "two_errors.s", testEnvProps));

        // The place begins with the path of the program, which the compiler resolves against the
        // working directory
        assertThat(failure.getErrors()).satisfiesExactly(
            first -> assertThat(first).endsWith(
                "two_errors.s:2: Argument 2 for instruction 'SETV' has the wrong type. Expected VECTOR, but got LABEL."),
            second -> assertThat(second).endsWith(
                "two_errors.s:3: Argument 1 for instruction 'PUSV' has the wrong type. Expected VECTOR, but got LABEL."));
        assertThat(failure.getErrors()).noneMatch(error -> error.contains("[ERROR]") || error.contains("\n"));
        assertThat(failure.getMessage()).as("the message is the summary of the diagnostics, as before")
            .isEqualTo("[ERROR] " + failure.getErrors().get(0) + "\n[ERROR] " + failure.getErrors().get(1));
    }

    @Test
    void thrownAnywhereElseItOffersItsOneMessage() {
        assertThat(new CompilationException("No program").getErrors()).containsExactly("No program");
        assertThat(new CompilationException("No program", new IllegalStateException()).getErrors())
            .containsExactly("No program");
        CompilationException placed = new CompilationException("No program",
            new SourceInfo("main.evo", 3, 1, "main", 0));
        assertThat(placed.getErrors()).containsExactly(placed.getMessage());
    }
}
