package org.evochora.architecture;

import static com.tngtech.archunit.lang.SimpleConditionEvent.violated;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

import org.evochora.util.ConfigReader;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaConstructorCall;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTag;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.typesafe.config.Config;

/**
 * Keeps the classes that hold a component's settings in one form.
 * <p>
 * A component reads its settings through a class of its own, named after it and ending in
 * {@code Settings}, which is built once at startup and fails there for a setting that is missing
 * and for one it does not know.
 * Such a class is recognised here by its name and by taking a {@link Config}. Each of them
 * <ul>
 *   <li>is not public: it belongs to the one component beside it,</li>
 *   <li>is built by a static method {@code fromConfig},</li>
 *   <li>reads the configuration only through {@link ConfigReader}, so that a missing setting fails
 *       in the same way and with the same message everywhere,</li>
 *   <li>builds a {@link ConfigReader} only with a {@link ConfigReader.Keys} object that names the
 *       keys its block knows, or obtains one for a nested block from {@link ConfigReader#block}, or
 *       one for each entry of a block of entries under free names from
 *       {@link ConfigReader#entries}, both of which take the keys as well, so that a key it does
 *       not know is rejected.</li>
 * </ul>
 * The last two hold for the types nested in it as well.
 * A class that reads its configuration without such a class is not checked here.
 * <p>
 * The import options are those of {@link PackageDependencyRulesTest}, so that the classes are
 * imported once for both.
 */
@AnalyzeClasses(packages = "org.evochora", importOptions = {ImportOption.DoNotIncludeTests.class, ExcludeTestFixturesAndJmh.class})
@ArchTag("integration")
class ConfigSettingsRulesTest {

    private static final String FACTORY = "fromConfig";

    @ArchTest
    static void aSettingsClassBelongsToItsComponentAndIsBuiltByFromConfig(JavaClasses classes) {
        classes().that(areSettingsClasses())
                .should().notBePublic()
                .andShould(haveTheStaticFactory())
                .because("every settings class is built the same way, by the component beside it")
                .check(classes);
    }

    @ArchTest
    static void aSettingsClassReadsTheConfigurationThroughTheConfigReader(JavaClasses classes) {
        classes().that(areSettingsClassesOrNestedInOne())
                .should(notCallTheConfigurationDirectly())
                .because("ConfigReader fails for a missing setting in the same way everywhere")
                .check(classes);
    }

    @ArchTest
    static void aSettingsClassRejectsTheKeysItDoesNotKnow(JavaClasses classes) {
        classes().that(areSettingsClassesOrNestedInOne())
                .should(buildTheConfigReaderOnlyWithTheKnownKeys())
                .because("a settings class rejects a key it does not know, through ConfigReader")
                .check(classes);
    }

    private static DescribedPredicate<JavaClass> areSettingsClasses() {
        return new DescribedPredicate<>("are settings classes read from the configuration") {
            @Override
            public boolean test(JavaClass javaClass) {
                return javaClass.isTopLevelClass() && isSettingsClass(javaClass);
            }
        };
    }

    private static DescribedPredicate<JavaClass> areSettingsClassesOrNestedInOne() {
        return new DescribedPredicate<>("are settings classes read from the configuration, or nested in one") {
            @Override
            public boolean test(JavaClass javaClass) {
                JavaClass outermost = javaClass;
                while (outermost.getEnclosingClass().isPresent()) {
                    outermost = outermost.getEnclosingClass().get();
                }
                return isSettingsClass(outermost);
            }
        };
    }

    private static boolean isSettingsClass(JavaClass topLevelClass) {
        return topLevelClass.getSimpleName().endsWith("Settings")
            && topLevelClass.getDirectDependenciesFromSelf().stream()
                .anyMatch(dependency -> dependency.getTargetClass().isEquivalentTo(Config.class));
    }

    private static ArchCondition<JavaClass> haveTheStaticFactory() {
        return new ArchCondition<>("have a static method " + FACTORY) {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                boolean hasFactory = javaClass.getMethods().stream()
                    .anyMatch(method -> method.getName().equals(FACTORY)
                        && method.getModifiers().contains(JavaModifier.STATIC));
                if (!hasFactory) {
                    events.add(violated(javaClass, javaClass.getName() + " has no static method " + FACTORY));
                }
            }
        };
    }

    private static ArchCondition<JavaClass> notCallTheConfigurationDirectly() {
        return new ArchCondition<>("not call a method of Config") {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                for (JavaMethodCall call : javaClass.getMethodCallsFromSelf()) {
                    if (call.getTargetOwner().isEquivalentTo(Config.class)) {
                        events.add(violated(javaClass, call.getDescription()));
                    }
                }
            }
        };
    }

    private static ArchCondition<JavaClass> buildTheConfigReaderOnlyWithTheKnownKeys() {
        return new ArchCondition<>("build a ConfigReader only with the keys its block knows") {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                for (JavaConstructorCall call : javaClass.getConstructorCallsFromSelf()) {
                    if (call.getTargetOwner().isEquivalentTo(ConfigReader.class)
                            && call.getTarget().getRawParameterTypes().stream()
                                .noneMatch(type -> type.isEquivalentTo(ConfigReader.Keys.class))) {
                        events.add(violated(javaClass, call.getDescription()));
                    }
                }
            }
        };
    }
}
