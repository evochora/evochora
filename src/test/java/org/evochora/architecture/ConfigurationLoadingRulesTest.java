package org.evochora.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import org.evochora.cli.CommandLineInterface;
import org.evochora.cli.config.ConfigLoader;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTag;
import com.tngtech.archunit.junit.ArchTest;

/**
 * Keeps the loading of the configuration in one place.
 * <p>
 * {@link CommandLineInterface} loads the configuration through {@link ConfigLoader} and keeps it
 * to itself: it hands the block {@code commandline} to the commands and the block {@code node} to
 * the node, and every other part reads only the block it is given. A class that loaded the
 * configuration itself could read beside or above its block, so no class but
 * {@link CommandLineInterface} uses {@link ConfigLoader}, apart from the loader and the types
 * nested in it.
 * <p>
 * The import options are those of {@link PackageDependencyRulesTest}, so that the classes are
 * imported once for both.
 */
@AnalyzeClasses(packages = "org.evochora", importOptions = {ImportOption.DoNotIncludeTests.class, ExcludeTestFixturesAndJmh.class})
@ArchTag("integration")
class ConfigurationLoadingRulesTest {

    @ArchTest
    static void onlyTheCommandLineInterfaceLoadsTheConfiguration(JavaClasses classes) {
        noClasses().that().doNotBelongToAnyOf(CommandLineInterface.class, ConfigLoader.class)
                .should().dependOnClassesThat().belongToAnyOf(ConfigLoader.class)
                .because("CommandLineInterface loads the configuration and hands each part only its block")
                .check(classes);
    }
}
