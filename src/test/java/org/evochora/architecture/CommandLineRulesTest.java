package org.evochora.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTag;
import com.tngtech.archunit.junit.ArchTest;

/**
 * Keeps the parts of the command line apart.
 * <p>
 * The command line has three parts: the contract of a command in {@code cli.spi}; the commands, one
 * package each under {@code cli.commands}, with their base classes in {@code cli.commands} itself;
 * and the start, which loads the configuration, builds the commands from it and carries them out,
 * in {@code cli} itself, {@code cli.config} and {@code cli.console}.
 * <ul>
 *   <li>The contract uses nothing else of the command line, so that a command depends on it
 *       alone.</li>
 *   <li>A command uses, of the command line, only the contract, the base classes and its own
 *       package: neither the start nor another command.</li>
 *   <li>The start depends on no single command: it builds the commands from the classes the
 *       configuration names.</li>
 * </ul>
 * <p>
 * The import options are those of {@link PackageDependencyRulesTest}, so that the classes are
 * imported once for both.
 */
@AnalyzeClasses(packages = "org.evochora", importOptions = {ImportOption.DoNotIncludeTests.class, ExcludeTestFixturesAndJmh.class})
@ArchTag("integration")
class CommandLineRulesTest {

    private static final String CLI = "org.evochora.cli";
    private static final String SPI = CLI + ".spi";
    private static final String COMMANDS = CLI + ".commands";

    @ArchTest
    static void theContractUsesNothingElseOfTheCommandLine(JavaClasses classes) {
        noClasses().that().resideInAPackage(SPI + "..")
                .should().dependOnClassesThat(inTheCommandLineOutside(SPI))
                .because("a command depends on the contract alone")
                .check(classes);
    }

    @ArchTest
    static void aCommandUsesNotTheStart(JavaClasses classes) {
        noClasses().that().resideInAPackage(COMMANDS + "..")
                .should().dependOnClassesThat().resideInAnyPackage(CLI, CLI + ".config..", CLI + ".console..")
                .because("a command reaches the configuration only through its context")
                .check(classes);
    }

    @ArchTest
    static void aCommandUsesNoOtherCommand(JavaClasses classes) {
        slices().matching(COMMANDS + ".(*)..")
                .should().notDependOnEachOther()
                .because("each command keeps everything that belongs to it in its own package")
                .check(classes);
    }

    @ArchTest
    static void theStartDependsOnNoSingleCommand(JavaClasses classes) {
        noClasses().that().resideInAnyPackage(CLI, CLI + ".config..", CLI + ".console..", SPI + "..")
                .should().dependOnClassesThat(inASingleCommand())
                .because("the start builds the commands from the classes the configuration names")
                .check(classes);
    }

    private static DescribedPredicate<JavaClass> inTheCommandLineOutside(String part) {
        return new DescribedPredicate<>("lie in the command line outside " + part) {
            @Override
            public boolean test(JavaClass javaClass) {
                String packageName = javaClass.getPackageName();
                return (packageName.equals(CLI) || packageName.startsWith(CLI + "."))
                    && !(packageName.equals(part) || packageName.startsWith(part + "."));
            }
        };
    }

    private static DescribedPredicate<JavaClass> inASingleCommand() {
        return new DescribedPredicate<>("lie in the package of a single command") {
            @Override
            public boolean test(JavaClass javaClass) {
                return javaClass.getPackageName().startsWith(COMMANDS + ".");
            }
        };
    }
}
