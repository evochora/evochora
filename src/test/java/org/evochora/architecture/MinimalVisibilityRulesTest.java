package org.evochora.architecture;

import static com.tngtech.archunit.lang.SimpleConditionEvent.violated;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.LineNumber;
import java.lang.classfile.instruction.ReturnInstruction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.evochora.cli.commands.video.AbstractFrameRenderer;
import org.evochora.cli.commands.video.IOverlayRenderer;
import org.evochora.cli.spi.ICommand;
import org.evochora.cli.spi.ICommandContext;
import org.evochora.datapipeline.api.analytics.IAnalyticsPlugin;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.IResourceInitializer;
import org.evochora.datapipeline.api.services.IService;
import org.evochora.datapipeline.api.services.ServiceBindings;
import org.evochora.datapipeline.resources.database.h2.IH2EnvStorageStrategy;
import org.evochora.datapipeline.resources.database.h2.IH2OrgStorageStrategy;
import org.evochora.node.spi.ControllerDependencies;
import org.evochora.node.spi.IController;
import org.evochora.node.spi.IProcess;
import org.evochora.runtime.spi.ILabelMatchingStrategy;
import org.evochora.runtime.spi.IRandomProvider;
import org.evochora.runtime.spi.ISimulationPlugin;
import org.evochora.runtime.spi.thermodynamics.IThermodynamicPolicy;

import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaConstructor;
import com.tngtech.archunit.core.domain.JavaField;
import com.tngtech.archunit.core.domain.JavaMember;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.domain.properties.HasModifiers;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTag;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.library.freeze.FreezingArchRule;
import com.tngtech.archunit.library.freeze.TextFileBasedViolationStore;
import com.tngtech.archunit.library.freeze.ViolationStore;
import com.typesafe.config.Config;

/**
 * Keeps every class and every member of the production code no more visible than the production code
 * needs it.
 * <p>
 * A field, a method, a constructor or a nested type that no other class of the production code uses is
 * private, and what no class of another package uses is not public. A top-level class and the types
 * nested in it count as one class here, because each of them reaches the private members of the others.
 * Only production code is imported, so the use by a test is no reason for a visibility.
 * <p>
 * A member is used by whoever calls, reads or writes it or refers to it as a method reference, and a
 * method also by whoever overrides it. A type is used by whoever depends on it, and by whoever uses a
 * member that has it in its signature.
 * <p>
 * What the compiled code does not show as a use, or what the language does not allow to be narrower, is
 * exempt. Each {@link Exemption} says what it covers and why. An abstract method cannot be private and is
 * only checked for being public.
 * <p>
 * <strong>Two lists.</strong> A place that is more visible than needed fails the test, unless it stands in
 * one of two lists, which lie under {@code src/test/resources/architecture}:
 * <ul>
 *   <li>The <em>known violations</em>, {@code known-visibility-violations.txt}, are the places that broke the
 *       rule when it was introduced. They are tolerated and not approved: nobody has looked at them one by
 *       one, and the list only gets shorter. A line goes when its place is narrowed, deleted or used: the
 *       test run then takes it out of the file, and the changed file is committed with the change. Nobody
 *       adds a line. A line names the visibility its place has, so a place that is opened further is a new
 *       violation, and so is one that was renamed, moved, given other parameters or narrowed only in part. It
 *       has to be as narrow as the rule asks. The run that reports it has already taken the old line out of
 *       the file, so whoever undoes the change restores the file as well.</li>
 *   <li>The <em>intended exceptions</em>, {@code intended-visibility-exceptions.txt}, are the places that were
 *       looked at and stay as they are, each with its reason. The maintainer decides on every entry; the
 *       test writes nothing into this file. An exception is visible in its package and no further. The test
 *       fails for an entry that no longer holds and says that it has to go, and for one it cannot read.</li>
 * </ul>
 * <strong>Creating the list of the known violations.</strong> A test run never creates the list and never
 * adds to it: where the list is missing, or the text of the rule is no longer the one it was made for, the
 * test fails. A change to the rule is the one occasion to create it anew, with
 * <pre>
 * {@value KnownViolations#CREATE}=true ./gradlew test --rerun --tests '*MinimalVisibilityRulesTest'
 * </pre>
 * The new list is then compared with the old one, so that no violation enters it unseen.
 * <p>
 * The import options are those of {@link PackageDependencyRulesTest}, so that the classes are imported
 * once for both.
 */
@AnalyzeClasses(packages = "org.evochora", importOptions = {ImportOption.DoNotIncludeTests.class, ExcludeTestFixturesAndJmh.class})
@ArchTag("integration")
class MinimalVisibilityRulesTest {

    /** Where the two lists lie, seen from the project directory, in which Gradle runs the tests. */
    private static final Path LISTS = Path.of("src/test/resources/architecture");

    /** A line of the intended exceptions. */
    private static final Pattern ENTRY =
        Pattern.compile("(?<place>(Type|Field|Method|Constructor) [^\\s|][^|]*[^\\s|]) \\| \\S.*");

    /** The intended exceptions. */
    private static final Path INTENDED_EXCEPTIONS = LISTS.resolve("intended-visibility-exceptions.txt");

    @ArchTest
    static void nothingIsMoreVisibleThanTheProductionCodeNeedsIt(JavaClasses classes) {
        FreezingArchRule.freeze(classes().should(beNoMoreVisibleThanNeeded())
                .because("a visibility that only a test needs, or nobody, is a promise the production code does not make"))
            .persistIn(new KnownViolations())
            .check(classes);
    }

    @ArchTest
    static void everyIntendedExceptionStillHolds(JavaClasses classes) {
        assertThat(readIntendedExceptions().stream().flatMap(place -> faultOf(place, classes).stream()))
            .as("entries of " + INTENDED_EXCEPTIONS + " that no longer hold").isEmpty();
    }

    /**
     * Reads the places of the intended exceptions.
     *
     * @return the places, each named as the message of the rule names it
     * @throws IllegalStateException if a line that is neither empty nor a comment is no entry, has no
     *                               reason or names a place a second time; the message names the line
     */
    private static Set<String> readIntendedExceptions() {
        Set<String> places = new LinkedHashSet<>();
        try {
            for (String line : Files.readAllLines(INTENDED_EXCEPTIONS)) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                Matcher entry = ENTRY.matcher(line);
                if (!entry.matches()) {
                    throw new IllegalStateException(INTENDED_EXCEPTIONS + ": not of the form '<kind> <full name> | <reason>': " + line);
                }
                if (!places.add(entry.group("place"))) {
                    throw new IllegalStateException(INTENDED_EXCEPTIONS + ": names a place a second time: " + line);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the intended exceptions", e);
        }
        return places;
    }

    /** Says why an intended exception has to go, or nothing where it holds. */
    private static Optional<String> faultOf(String exception, JavaClasses classes) {
        String remove = "Remove the entry '" + exception + "': ";
        for (JavaClass type : classes) {
            if (nameOf(type).equals(exception)) {
                return faultOf(type, type, usersOf(type)).map(remove::concat);
            }
            for (JavaMember member : type.getMembers()) {
                if (nameOf(member).equals(exception)) {
                    return faultOf(type, member, usersOf(member)).map(remove::concat);
                }
            }
        }
        return Optional.of(remove + "the production code has no such place");
    }

    private static String nameOf(JavaClass type) {
        return "Type " + type.getName();
    }

    private static String nameOf(JavaMember member) {
        String name = member.getOwner().getName() + "." + member.getName();
        if (!(member instanceof JavaCodeUnit unit)) {
            return "Field " + name;
        }
        return (unit instanceof JavaMethod ? "Method " : "Constructor ") + name + unit.getRawParameterTypes().stream()
            .map(MinimalVisibilityRulesTest::nameInTheSource).collect(Collectors.joining(", ", "(", ")"));
    }

    /** The name of a type with an array written as the source writes it, {@code int[]} instead of {@code [I}. */
    private static String nameInTheSource(JavaClass type) {
        return type.isArray() ? nameInTheSource(type.getComponentType()) + "[]" : type.getName();
    }

    private static String visibilityOf(HasModifiers element) {
        return Stream.of(JavaModifier.PUBLIC, JavaModifier.PROTECTED, JavaModifier.PRIVATE)
            .filter(element.getModifiers()::contains).map(modifier -> modifier.name().toLowerCase(Locale.ROOT))
            .findFirst().orElse("package-private");
    }

    private static Optional<String> faultOf(JavaClass owner, HasModifiers element, Set<JavaClass> users) {
        Set<JavaModifier> modifiers = element.getModifiers();
        if (modifiers.contains(JavaModifier.PRIVATE)) {
            return Optional.of("the place is private");
        }
        if (modifiers.contains(JavaModifier.PUBLIC) || modifiers.contains(JavaModifier.PROTECTED)) {
            return Optional.of("the place is visible beyond its package, which an exception must not be");
        }
        return users.stream().filter(user -> !user.equals(outermost(owner))).map(JavaClass::getName).min(String::compareTo)
            .map(user -> user + " uses the place, so that it is as visible as it has to be");
    }

    /**
     * The list of the known violations in the project's sources, which a test run shortens and does not
     * extend.
     */
    private static final class KnownViolations implements ViolationStore {

        /** The environment variable that lets a test run create the list. */
        private static final String CREATE = "CREATE_KNOWN_VISIBILITY_VIOLATIONS";

        /** Holds the text of the rule the list was made for; its name is given by ArchUnit. */
        private static final Path RULES = LISTS.resolve("stored.rules");

        private final boolean creating = "true".equals(System.getenv(CREATE));
        private final TextFileBasedViolationStore files = new TextFileBasedViolationStore(_ -> "known-visibility-violations.txt");

        @Override
        public void initialize(Properties properties) {
            try {
                if (creating) {
                    Files.deleteIfExists(RULES);
                } else if (!Files.exists(RULES)) {
                    throw new IllegalStateException("The list of the known violations is missing: there is no " + RULES);
                }
            } catch (IOException e) {
                throw new UncheckedIOException("Cannot remove " + RULES, e);
            }
            Properties settings = new Properties();
            settings.setProperty("default.path", LISTS.toString());
            settings.setProperty("default.allowStoreCreation", String.valueOf(creating));
            files.initialize(settings);
        }

        @Override
        public boolean contains(ArchRule rule) {
            if (!creating && !files.contains(rule)) {
                throw new IllegalStateException("The list of the known violations was made for another text of the rule than '"
                    + rule.getDescription() + "'");
            }
            return !creating;
        }

        @Override
        public void save(ArchRule rule, List<String> violations) {
            if (!creating && !files.getViolations(rule).containsAll(violations)) {
                throw new IllegalStateException("A test run does not add to the list of the known violations");
            }
            files.save(rule, violations);
        }

        @Override
        public List<String> getViolations(ArchRule rule) {
            return files.getViolations(rule);
        }
    }

    /** Why a type or a member may be more visible than its uses in the compiled code show. */
    private enum Exemption {

        /** The Protobuf messages: their visibility is decided by the generator, not in this project. */
        GENERATED_BY_PROTOC {
            @Override
            boolean covers(JavaClass owner, HasModifiers element) {
                return owner.getPackageName().equals("org.evochora.datapipeline.api.contracts");
            }
        },

        /**
         * What the compiler adds without a counterpart in the source: bridge methods, the bodies of
         * lambdas, the methods {@code values} and {@code valueOf} of an enum, the constructor of an
         * anonymous class, and the interface a {@code package-info.java} becomes.
         */
        ADDED_BY_THE_COMPILER {
            @Override
            boolean covers(JavaClass owner, HasModifiers element) {
                return element.getModifiers().contains(JavaModifier.SYNTHETIC)
                    || element.getModifiers().contains(JavaModifier.BRIDGE)
                    || owner.getSimpleName().equals("package-info")
                    || element instanceof JavaMethod method && owner.isEnum() && method.getModifiers().contains(JavaModifier.STATIC)
                        && (method.getName().equals("values") && method.getRawParameterTypes().isEmpty()
                            || method.getName().equals("valueOf") && hasParameters(method, List.of(String.class)))
                    || element instanceof JavaConstructor && owner.isAnonymousClass();
            }
        },

        /**
         * The default constructor of a class that declares none: it has the visibility of the class, and
         * the class is checked. The compiler gives the closing brace of a declared constructor a line
         * number, and a default constructor has no closing brace. The default constructor of
         * an inner or a local class has parameters, for the object around it.
         */
        DEFAULT_CONSTRUCTOR {
            @Override
            boolean covers(JavaClass owner, HasModifiers element) {
                return element instanceof JavaConstructor constructor && isUndeclared(owner, constructor);
            }
        },

        /**
         * What the language makes public or requires to be as visible as its type: the members
         * and nested types of an interface or an annotation, the constants of an enum, and the canonical
         * constructor and the accessors of a record.
         */
        VISIBLE_BY_THE_LANGUAGE {
            @Override
            boolean covers(JavaClass owner, HasModifiers element) {
                return element instanceof JavaMember && owner.isInterface()
                    || element instanceof JavaClass type && type.getEnclosingClass().filter(JavaClass::isInterface).isPresent()
                    || element instanceof JavaField && element.getModifiers().contains(JavaModifier.ENUM)
                    || owner.isRecord() && element instanceof JavaCodeUnit unit && isGivenByTheComponents(owner, unit);
            }
        },

        /**
         * A constant whose value the compiler writes into the class that uses it, and a type that declares
         * such a constant: the compiled code holds the value and no trace of the constant or its type.
         */
        INLINED_CONSTANT {
            @Override
            boolean covers(JavaClass owner, HasModifiers element) {
                if (element instanceof JavaClass type) {
                    return type.getFields().stream()
                        .anyMatch(field -> !field.getModifiers().contains(JavaModifier.PRIVATE) && covers(type, field));
                }
                return element instanceof JavaField field && field.getModifiers().contains(JavaModifier.STATIC)
                    && field.getModifiers().contains(JavaModifier.FINAL)
                    && (field.getRawType().isPrimitive() || field.getRawType().isEquivalentTo(String.class))
                    && classFile(owner).fields().stream().filter(model -> model.fieldName().equalsString(field.getName()))
                        .anyMatch(model -> model.findAttribute(Attributes.constantValue()).isPresent());
            }
        },

        /**
         * A method that overrides or implements one of a supertype, the project's own or a library's: it
         * cannot be less visible than that one, and a call names the supertype. It covers as well the
    X         */
        REQUIRED_BY_A_SUPERTYPE {
            @Override
            boolean covers(JavaClass owner, HasModifiers element) {
                return element instanceof JavaMethod method && !method.getModifiers().contains(JavaModifier.STATIC)
                    && Stream.concat(Stream.of(owner), owner.getAllSubclasses().stream()).anyMatch(type ->
                        superTypes(type).anyMatch(superType -> !superType.isAssignableTo(owner.getName())
                            && isOverridden(superType, method)));
            }
        },

        /**
         * A class whose name stands in the configuration or is derived from a word of the command line,
         * the one constructor it is built through by reflection, with exactly the parameters its kind
         * fixes, and the type that names the kind, which a class outside this project may implement.
         */
        BUILT_BY_REFLECTION {
            private final Map<Class<?>, List<Class<?>>> constructorOfAKind = Map.ofEntries(
                Map.entry(ICommand.class, List.of(ICommandContext.class)),
                Map.entry(IProcess.class, List.of(String.class, Map.class, Config.class)),
                Map.entry(IController.class, List.of(ControllerDependencies.class, Config.class)),
                Map.entry(IResource.class, List.of(String.class, Config.class)),
                Map.entry(IResourceInitializer.class, List.of()),
                Map.entry(IService.class, List.of(String.class, Config.class, ServiceBindings.class)),
                Map.entry(IAnalyticsPlugin.class, List.of(String.class, Config.class)),
                Map.entry(IH2EnvStorageStrategy.class, List.of(Config.class)),
                Map.entry(IH2OrgStorageStrategy.class, List.of(Config.class)),
                Map.entry(ISimulationPlugin.class, List.of(IRandomProvider.class, Config.class)),
                Map.entry(IThermodynamicPolicy.class, List.of(Config.class)),
                Map.entry(ILabelMatchingStrategy.class, List.of(Config.class)),
                Map.entry(IOverlayRenderer.class, List.of()),
                Map.entry(AbstractFrameRenderer.class, List.of()));

            @Override
            boolean covers(JavaClass owner, HasModifiers element) {
                if (element instanceof JavaClass type) {
                    return constructorOfAKind.keySet().stream().anyMatch(type::isEquivalentTo)
                        || type.getConstructors().stream().anyMatch(constructor -> covers(type, constructor));
                }
                return element instanceof JavaConstructor constructor
                    && constructor.getModifiers().contains(JavaModifier.PUBLIC)
                    && !owner.getModifiers().contains(JavaModifier.ABSTRACT)
                    && constructorOfAKind.entrySet().stream().anyMatch(kind ->
                        owner.isAssignableTo(kind.getKey()) && hasParameters(constructor, kind.getValue()));
            }
        },

        /**
         * The public fields of the views the HTTP API answers with: Jackson writes a class that is no record
         * through its public fields, and leaves out one that is not public.
         */
        WRITTEN_BY_JACKSON {
            @Override
            boolean covers(JavaClass owner, HasModifiers element) {
                return element instanceof JavaField field && !field.getModifiers().contains(JavaModifier.STATIC)
                    && field.getModifiers().contains(JavaModifier.PUBLIC)
                    && owner.getPackageName().equals("org.evochora.datapipeline.api.resources.database.dto");
            }
        },

        /**
         * The entry point of a program, which the JVM calls, and the class that declares it, which the JVM
         * loads by its name.
         */
        CALLED_BY_THE_JVM {
            @Override
            boolean covers(JavaClass owner, HasModifiers element) {
                if (element instanceof JavaClass type) {
                    return type.getMethods().stream().anyMatch(method -> covers(type, method));
                }
                return element instanceof JavaMethod method && method.getName().equals("main")
                    && method.getModifiers().contains(JavaModifier.STATIC) && hasParameters(method, List.of(String[].class));
            }
        };

        /**
         * Tells whether the exemption holds.
         *
         * @param owner the class that declares the member, or the type that is the element
         * @param element the member or the type
         */
        abstract boolean covers(JavaClass owner, HasModifiers element);
    }

    private static ArchCondition<JavaClass> beNoMoreVisibleThanNeeded() {
        return new ArchCondition<>("be no more visible, with their members, than the production code needs") {
            private final Set<String> intended = readIntendedExceptions();

            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                if (!javaClass.isAnonymousClass() && !javaClass.isLocalClass()) {
                    check(javaClass, nameOf(javaClass), javaClass, !javaClass.isTopLevelClass(), usersOf(javaClass), events);
                }
                for (JavaField field : javaClass.getFields()) {
                    check(javaClass, nameOf(field), field, true, usersOf(field), events);
                }
                for (JavaMethod method : javaClass.getMethods()) {
                    check(javaClass, nameOf(method), method, !method.getModifiers().contains(JavaModifier.ABSTRACT),
                        usersOf(method), events);
                }
                for (JavaConstructor constructor : javaClass.getConstructors()) {
                    check(javaClass, nameOf(constructor), constructor, true, usersOf(constructor), events);
                }
            }

            private void check(JavaClass owner, String name, HasModifiers element, boolean mayBePrivate, Set<JavaClass> users,
                               ConditionEvents events) {
                if (element.getModifiers().contains(JavaModifier.PRIVATE)) {
                    return;
                }
                JavaClass outermost = outermost(owner);
                String fault;
                if (mayBePrivate && users.stream().allMatch(user -> user.equals(outermost))) {
                    fault = "no other class uses it";
                } else if (element.getModifiers().contains(JavaModifier.PUBLIC)
                        && users.stream().allMatch(user -> user.getPackageName().equals(owner.getPackageName()))) {
                    fault = "no other package uses it";
                } else {
                    return;
                }
                if (!intended.contains(name) && Arrays.stream(Exemption.values()).noneMatch(exemption -> exemption.covers(owner, element))) {
                    events.add(violated(owner, name + " is " + visibilityOf(element) + ", and " + fault));
                }
            }
        };
    }

    /** The outermost classes that use a type: that depend on it, or use a member with it in its signature. */
    private static Set<JavaClass> usersOf(JavaClass type) {
        Set<JavaClass> users = new HashSet<>();
        for (Dependency dependency : type.getDirectDependenciesToSelf()) {
            users.add(outermost(dependency.getOriginClass()));
        }
        Stream.of(
                type.getFieldsWithTypeOfSelf().stream(),
                type.getMethodsWithReturnTypeOfSelf().stream(),
                type.getMethodsWithParameterTypeOfSelf().stream(),
                type.getConstructorsWithParameterTypeOfSelf().stream())
            .flatMap(members -> members)
            .forEach(member -> users.addAll(usersOf(member)));
        return users;
    }

    /** The outermost classes that use a member: that access it, or override it. */
    private static Set<JavaClass> usersOf(JavaMember member) {
        Set<JavaClass> users = new HashSet<>();
        for (JavaAccess<?> access : member.getAccessesToSelf()) {
            users.add(outermost(access.getOriginOwner()));
        }
        if (member instanceof JavaMethod method && !method.getModifiers().contains(JavaModifier.STATIC)) {
            method.getOwner().getAllSubclasses().stream().filter(subclass -> isOverridden(method, subclass))
                .map(MinimalVisibilityRulesTest::outermost).forEach(users::add);
        }
        return users;
    }

    private static JavaClass outermost(JavaClass type) {
        return type.getEnclosingClass().map(MinimalVisibilityRulesTest::outermost).orElse(type);
    }

    private static Stream<JavaClass> superTypes(JavaClass type) {
        return Stream.concat(type.getAllRawSuperclasses().stream(), type.getAllRawInterfaces().stream());
    }

    /** Tells whether a subclass declares a method that overrides the given one. */
    private static boolean isOverridden(JavaMethod method, JavaClass subclass) {
        return subclass.getMethods().stream().anyMatch(candidate -> hasTheSignatureOf(candidate, method));
    }

    /**
     * Tells whether a supertype declares a method the given one overrides. Where a type parameter makes
     * the parameters of the two differ, the compiler gives the overriding class a bridge method with
     * those of the supertype.
     */
    private static boolean isOverridden(JavaClass superType, JavaMethod method) {
        Predicate<JavaMethod> declaredThere = candidate -> superType.getMethods().stream()
            .filter(declared -> !declared.getModifiers().contains(JavaModifier.PRIVATE)
                && !declared.getModifiers().contains(JavaModifier.STATIC))
            .anyMatch(declared -> hasTheSignatureOf(candidate, declared));
        return declaredThere.test(method)
            || method.getOwner().getMethods().stream()
                .filter(bridge -> bridge.getModifiers().contains(JavaModifier.BRIDGE) && bridge.getName().equals(method.getName())
                    && bridge.getRawParameterTypes().size() == method.getRawParameterTypes().size())
                .anyMatch(declaredThere);
    }

    private static boolean hasTheSignatureOf(JavaMethod one, JavaMethod other) {
        return one.getName().equals(other.getName()) && namesOf(one).equals(namesOf(other));
    }

    private static List<String> namesOf(JavaCodeUnit unit) {
        return unit.getRawParameterTypes().stream().map(JavaClass::getName).toList();
    }

    private static boolean hasParameters(JavaCodeUnit unit, List<Class<?>> types) {
        return namesOf(unit).equals(types.stream().map(Class::getName).toList());
    }

    /** Tells whether a constructor is the canonical one of a record, or a method an accessor of a component. */
    private static boolean isGivenByTheComponents(JavaClass record, JavaCodeUnit unit) {
        List<JavaField> components = record.getFields().stream()
            .filter(field -> !field.getModifiers().contains(JavaModifier.STATIC)).toList();
        if (unit instanceof JavaMethod) {
            return unit.getRawParameterTypes().isEmpty()
                && components.stream().anyMatch(component -> component.getName().equals(unit.getName()));
        }
        return unit.getRawParameterTypes().stream().map(JavaClass::getName).sorted().toList()
            .equals(components.stream().map(component -> component.getRawType().getName()).sorted().toList());
    }

    /** Tells whether a constructor does not stand in the source of its class, but was added by the compiler. */
    private static boolean isUndeclared(JavaClass type, JavaConstructor constructor) {
        MethodModel compiled = classFile(type).methods().stream()
            .filter(method -> method.methodName().equalsString("<init>")
                && method.methodType().equalsString(constructor.getDescriptor()))
            .findFirst().orElseThrow();
        CodeElement before = null;
        for (CodeElement element : compiled.code().orElseThrow()) {
            if (element instanceof ReturnInstruction) {
                return !(before instanceof LineNumber);
            }
            before = element;
        }
        throw new IllegalStateException("The constructor of " + type.getName() + " does not return");
    }

    private static ClassModel classFile(JavaClass type) {
        try (InputStream in = type.getSource().orElseThrow().getUri().toURL().openStream()) {
            return ClassFile.of().parse(in.readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the class file of " + type.getName(), e);
        }
    }
}
