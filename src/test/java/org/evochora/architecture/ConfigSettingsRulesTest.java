package org.evochora.architecture;

import static com.tngtech.archunit.lang.SimpleConditionEvent.violated;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

import java.util.List;
import java.util.Optional;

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
 * A component reads its settings through a class of its own, which is built once at startup and fails
 * there for a setting that is missing and for one it does not know. It is a type with the name
 * {@code Settings} in the class that reads the settings, or a class in a file of its own, named after
 * the component and ending in {@code Settings}.
 * The first is recognised here by its name, the second by its name and by taking a {@link Config}. Each
 * of them
 * <ul>
 *   <li>is not public: it belongs to the one component around it or beside it. The type
 *       {@code Settings} of a definition, a class whose name ends in {@code Definition}, may be: every
 *       component whose block holds such entries reads them through it,</li>
 *   <li>reads every value itself where it is built and takes none ready-made: a type {@code Settings}
 *       has one constructor, which takes the {@link ConfigReader} of the block; a class in a file of
 *       its own is built by a static method {@code fromConfig},</li>
 *   <li>reads the configuration only through {@link ConfigReader}, so that a missing setting fails
 *       in the same way and with the same message everywhere: it calls no method of {@link Config}. A
 *       block that belongs to someone else it may hold unread, as a {@link Config}, and hand on,</li>
 *   <li>builds a {@link ConfigReader} only through {@link ConfigReader#ofEntry} or
 *       {@link ConfigReader#named}, which take the keys its block knows, or obtains one for a nested
 *       block from {@link ConfigReader#block}, or one for each entry of a block of entries under
 *       free names from {@link ConfigReader#entries}, or one for each block of a list from {@link
 *       ConfigReader#elements}, all of which take the keys as well, so that a key it does not know is
 *       rejected,</li>
 *   <li>creates no exception itself: a value that breaks a rule of its own is reported through
 *       {@link ConfigReader#invalid}, so that every fault has the form of the reader and names the
 *       place of the value.</li>
 * </ul>
 * The last three hold for the types nested in it as well, and the one about the keys also for the
 * class around a type {@code Settings}, which builds the reader of the block.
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
    static void aSettingsClassBelongsToItsComponentAndIsBuiltFromTheConfiguration(JavaClasses classes) {
        classes().that(areSettingsClasses())
                .should(notBePublicUnlessItBelongsToADefinition())
                .andShould(beBuiltFromTheConfiguration())
                .because("every settings class is built the same way, by the component it belongs to")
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
        classes().that(areSettingsClassesOrNestedInOne().or(haveATypeSettings()))
                .should(buildTheConfigReaderOnlyWithTheKnownKeys())
                .because("a settings class rejects a key it does not know, through ConfigReader")
                .check(classes);
    }

    @ArchTest
    static void aSettingsClassReportsAFaultThroughTheConfigReader(JavaClasses classes) {
        classes().that(areSettingsClassesOrNestedInOne())
                .should(createNoException())
                .because("ConfigReader.invalid reports a fault with the setting and the place of its value")
                .check(classes);
    }

    private static DescribedPredicate<JavaClass> areSettingsClasses() {
        return new DescribedPredicate<>("are settings classes read from the configuration") {
            @Override
            public boolean test(JavaClass javaClass) {
                return isSettingsClass(javaClass);
            }
        };
    }

    private static DescribedPredicate<JavaClass> areSettingsClassesOrNestedInOne() {
        return new DescribedPredicate<>("are settings classes read from the configuration, or nested in one") {
            @Override
            public boolean test(JavaClass javaClass) {
                return isSettingsClass(javaClass)
                    || javaClass.getEnclosingClass().map(this::test).orElse(false);
            }
        };
    }

    private static DescribedPredicate<JavaClass> haveATypeSettings() {
        return new DescribedPredicate<>("have a type Settings") {
            @Override
            public boolean test(JavaClass javaClass) {
                return javaClass.getPackage().getClasses().stream()
                    .anyMatch(nested -> nested.getEnclosingClass().equals(Optional.of(javaClass)) && isSettingsClass(nested));
            }
        };
    }

    private static boolean isSettingsClass(JavaClass javaClass) {
        if (!javaClass.isTopLevelClass()) {
            return javaClass.getSimpleName().equals("Settings");
        }
        return javaClass.getSimpleName().endsWith("Settings")
            && dependsOnTheConfiguration(javaClass);
    }

    private static boolean dependsOnTheConfiguration(JavaClass javaClass) {
        return javaClass.getDirectDependenciesFromSelf().stream()
            .anyMatch(dependency -> dependency.getTargetClass().isEquivalentTo(Config.class));
    }

    private static boolean isSettingsOfADefinition(JavaClass javaClass) {
        return isSettingsClass(javaClass)
            && javaClass.getEnclosingClass().filter(outer -> outer.getSimpleName().endsWith("Definition")).isPresent();
    }

    private static ArchCondition<JavaClass> notBePublicUnlessItBelongsToADefinition() {
        return new ArchCondition<>("not be public, unless it is the type Settings of a definition") {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                if (javaClass.getModifiers().contains(JavaModifier.PUBLIC) && !isSettingsOfADefinition(javaClass)) {
                    events.add(violated(javaClass, javaClass.getName() + " is public"));
                }
            }
        };
    }

    private static ArchCondition<JavaClass> beBuiltFromTheConfiguration() {
        return new ArchCondition<>("have one constructor that takes the ConfigReader, or in a file of its own "
                + "a static method " + FACTORY) {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                if (javaClass.isTopLevelClass()) {
                    boolean hasFactory = javaClass.getMethods().stream()
                        .anyMatch(method -> method.getName().equals(FACTORY)
                            && method.getModifiers().contains(JavaModifier.STATIC));
                    if (!hasFactory) {
                        events.add(violated(javaClass, javaClass.getName() + " has no static method " + FACTORY));
                    }
                    return;
                }
                List<List<String>> constructors = javaClass.getConstructors().stream()
                    .map(constructor -> constructor.getRawParameterTypes().stream().map(JavaClass::getName).toList())
                    .toList();
                if (!constructors.equals(List.of(List.of(ConfigReader.class.getName())))) {
                    events.add(violated(javaClass, javaClass.getName()
                        + " must have one constructor, with the parameter (ConfigReader), but has " + constructors));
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
                for (JavaMethodCall call : javaClass.getMethodCallsFromSelf()) {
                    if (call.getTargetOwner().isEquivalentTo(ConfigReader.class)
                            && call.getTarget().getName().endsWith("WithoutKeyCheck")) {
                        events.add(violated(javaClass, call.getDescription()));
                    }
                }
            }
        };
    }

    private static ArchCondition<JavaClass> createNoException() {
        return new ArchCondition<>("create no exception") {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                for (JavaConstructorCall call : javaClass.getConstructorCallsFromSelf()) {
                    if (call.getTargetOwner().isAssignableTo(Throwable.class)) {
                        events.add(violated(javaClass, call.getDescription()));
                    }
                }
            }
        };
    }
}
