package org.evochora.architecture;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTag;
import com.tngtech.archunit.junit.ArchTest;

/**
 * Enforces which top-level packages may reference which other top-level packages, and which parts
 * of {@code datapipeline} may reference which other parts of it.
 * <p>
 * The permitted graph of the top-level packages is:
 * <pre>
 * cli          -&gt;  node, datapipeline, compiler, runtime
 * node         -&gt;  datapipeline, runtime
 * datapipeline -&gt;  compiler, runtime
 * compiler     -&gt;  runtime
 * runtime      -&gt;  (nothing)
 * util         -&gt;  (nothing)
 * </pre>
 * Every package but {@code runtime} may reference {@code util}, which holds the helpers that
 * belong to no part of Evochora and therefore sits below all of them.
 * <p>
 * This class is the authoritative statement of that graph. An import creating an edge the graph does
 * not permit fails a test here, naming the source class, the target class and the rule it violates.
 * The only ways forward are withdrawing the import or editing this class, and an edit to this class
 * is visible in review. The point is not to prevent dependencies but to make a new one surface as a
 * decision instead of disappearing into an import line, which is why the rules are kept short:
 * a long list that gets extended by reflex carries no signal.
 * <p>
 * {@code cli} sits at the top of the graph and may reference everything, so it has no rule of its
 * own. That it may not be referenced from anywhere follows from the rules below, each of which
 * excludes it.
 * <p>
 * Rules are written in the direction of the graph — "whom may I use" — so that they read the same
 * way the graph above does.
 * <p>
 * Inside {@code datapipeline} the rules keep a service apart from the resource it uses: a service
 * and a controller know a resource by its interface under {@code datapipeline.api}, never by the
 * class that implements it. That is what lets the configuration put another implementation behind
 * the same interface, one in the same process or one reached over a network.
 * <p>
 * The resources are built in three layers, each of which reaches only downwards: at the bottom
 * the base of the resources, the classes directly in {@code datapipeline.resources};
 * above it the backends under {@code datapipeline.backends}, which hold what the implementations of
 * one technology share across the kinds of resources; and above them the implementations of each
 * kind of resource. Nothing above the resources uses a backend, but for the node process that runs
 * a backend's server.
 * <p>
 * The Protobuf messages generated from {@code src/main/proto} are checked like any other
 * production code. What the generator emits is determined entirely by hand-written
 * {@code .proto} files — target package, class names and referenced types alike — so a
 * violation originating there is a violation of a {@code .proto} definition and is fixed at
 * that source.
 * <p>
 * Test code is not checked because it legitimately reaches across package boundaries; a rule
 * firing there constantly would end up being switched off. {@link ExcludeTestFixturesAndJmh}
 * says why the test fixtures and the JMH sources need an option of their own.
 */
@AnalyzeClasses(packages = "org.evochora", importOptions = {ImportOption.DoNotIncludeTests.class, ExcludeTestFixturesAndJmh.class})
@ArchTag("integration")
class PackageDependencyRulesTest {

    /** Package prefix of the Java sources belonging to this project. */
    private static final String ROOT = "org.evochora";

    /**
     * {@code runtime} is the base of the graph and references no other package of the project, so
     * that every part around the simulation core can be replaced without touching it.
     */
    @ArchTest
    static void runtimeDependsOnNoOtherTopLevelPackage(JavaClasses classes) {
        noClasses().that().resideInAPackage(ROOT + ".runtime..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        ROOT,
                        ROOT + ".compiler..",
                        ROOT + ".datapipeline..",
                        ROOT + ".node..",
                        ROOT + ".cli..",
                        ROOT + ".util..")
                .check(classes);
    }

    /**
     * {@code util} references no other top-level package.
     * <p>
     * It sits below every part of Evochora, so that each of them may use it: a helper that needed
     * one of them would make that part a dependency of all the others.
     */
    @ArchTest
    static void utilDependsOnNoOtherTopLevelPackage(JavaClasses classes) {
        noClasses().that().resideInAPackage(ROOT + ".util..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        ROOT + ".runtime..",
                        ROOT + ".compiler..",
                        ROOT + ".datapipeline..",
                        ROOT + ".node..",
                        ROOT + ".cli..")
                .check(classes);
    }

    /**
     * {@code compiler} may reference {@code runtime} only.
     * <p>
     * The dependency on the runtime is intended: the instruction set is what the compiler targets.
     * Everything else is above the compiler in the graph.
     */
    @ArchTest
    static void compilerDependsOnRuntimeOnly(JavaClasses classes) {
        noClasses().that().resideInAPackage(ROOT + ".compiler..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        ROOT + ".datapipeline..",
                        ROOT + ".node..",
                        ROOT + ".cli..")
                .check(classes);
    }

    /**
     * {@code datapipeline} may reference {@code compiler} and {@code runtime}.
     * <p>
     * It must not reference {@code node}: process wrappers belong to {@code node} and domain logic
     * to {@code datapipeline}, so the adapter between the two lives on node's side.
     */
    @ArchTest
    static void datapipelineDependsOnCompilerAndRuntimeOnly(JavaClasses classes) {
        noClasses().that().resideInAPackage(ROOT + ".datapipeline..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        ROOT + ".node..",
                        ROOT + ".cli..")
                .check(classes);
    }

    /**
     * {@code node} may reference {@code datapipeline} and {@code runtime}.
     * <p>
     * Node owns process lifecycles, not what runs inside them, and it has no reason to know the
     * compiler.
     */
    @ArchTest
    static void nodeDependsOnDatapipelineAndRuntimeOnly(JavaClasses classes) {
        noClasses().that().resideInAPackage(ROOT + ".node..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        ROOT + ".compiler..",
                        ROOT + ".cli..")
                .check(classes);
    }

    /**
     * {@code datapipeline.api} references neither a resource nor a service.
     * <p>
     * It holds what resources and services agree on. An interface that named one of their classes
     * would tie everything that uses it to that class.
     */
    @ArchTest
    static void datapipelineApiDependsOnNoResourceAndNoService(JavaClasses classes) {
        noClasses().that().resideInAPackage(ROOT + ".datapipeline.api..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        ROOT + ".datapipeline.resources..",
                        ROOT + ".datapipeline.services..")
                .check(classes);
    }

    /**
     * A resource references no service.
     * <p>
     * A resource serves whichever service the configuration binds to it and cannot know which.
     */
    @ArchTest
    static void datapipelineResourcesDependOnNoService(JavaClasses classes) {
        noClasses().that().resideInAPackage(ROOT + ".datapipeline.resources..")
                .should().dependOnClassesThat().resideInAPackage(ROOT + ".datapipeline.services..")
                .check(classes);
    }

    /**
     * A service references no class that implements a resource.
     * <p>
     * It is handed its resources by the service manager and uses them through the interfaces under
     * {@code datapipeline.api.resources}. A service that named an implementation would run against
     * that one only.
     */
    @ArchTest
    static void datapipelineServicesDependOnNoResourceImplementation(JavaClasses classes) {
        noClasses().that().resideInAPackage(ROOT + ".datapipeline.services..")
                .should().dependOnClassesThat().resideInAPackage(ROOT + ".datapipeline.resources..")
                .check(classes);
    }

    /**
     * The HTTP process of the node references no class that implements a resource.
     * <p>
     * Its controllers read from resources as the services write to them, through the interfaces
     * the configuration binds.
     */
    @ArchTest
    static void httpProcessDependsOnNoResourceImplementation(JavaClasses classes) {
        noClasses().that().resideInAPackage(ROOT + ".node.processes.http..")
                .should().dependOnClassesThat().resideInAPackage(ROOT + ".datapipeline.resources..")
                .check(classes);
    }

    /**
     * A backend references, of the project, only the backends, the base of the resources and
     * {@code util}.
     * <p>
     * A backend holds what the resources of one technology share across the kinds of resources,
     * such as opening a database or connecting to a broker. It serves whichever resource of that
     * technology uses it, so it knows none of them, no service and no interface under
     * {@code datapipeline.api}; what it builds on is the base the resources share, the classes
     * directly in {@code datapipeline.resources}.
     */
    @ArchTest
    static void backendsDependOnTheBaseOfTheResourcesAndUtilOnly(JavaClasses classes) {
        noClasses().that().resideInAPackage(ROOT + ".datapipeline.backends..")
                .should().dependOnClassesThat(resideInAPackage(ROOT + "..")
                        .and(not(resideInAnyPackage(
                                ROOT + ".datapipeline.backends..",
                                ROOT + ".datapipeline.resources",
                                ROOT + ".util.."))))
                .check(classes);
    }

    /**
     * The backend of one technology references the backend of no other.
     * <p>
     * Each backend serves the resources of its own technology. One that used another would tie the
     * resources of the first technology to the second.
     */
    @ArchTest
    static void backendsDependOnNoOtherBackend(JavaClasses classes) {
        slices().matching(ROOT + ".datapipeline.backends.(*)..")
                .should().notDependOnEachOther()
                .check(classes);
    }

    /**
     * Only the resources that implement a kind of resource, and the node process that runs a
     * backend's server, reference a backend.
     * <p>
     * A backend is how an implementation reaches its technology. Everything above the resources
     * knows them by their interfaces under {@code datapipeline.api}, so a service, the service
     * manager, the HTTP process or the command line interface that used a backend would run
     * against that technology only. The base of the resources serves every implementation and
     * therefore knows no technology either.
     */
    @ArchTest
    static void onlyResourceImplementationsAndTheBrokerProcessDependOnBackends(JavaClasses classes) {
        noClasses().that().resideOutsideOfPackages(
                        ROOT + ".datapipeline.backends..",
                        ROOT + ".datapipeline.resources.*..",
                        ROOT + ".node.processes.broker..")
                .should().dependOnClassesThat().resideInAPackage(ROOT + ".datapipeline.backends..")
                .check(classes);
    }

    /**
     * The node process that runs the broker references no backend but that of the broker.
     * <p>
     * It starts and stops the embedded Artemis broker through the backend of that technology,
     * which is the one reason a node process may use a backend at all.
     */
    @ArchTest
    static void brokerProcessDependsOnTheArtemisBackendOnly(JavaClasses classes) {
        noClasses().that().resideInAPackage(ROOT + ".node.processes.broker..")
                .should().dependOnClassesThat(resideInAPackage(ROOT + ".datapipeline.backends..")
                        .and(not(resideInAPackage(ROOT + ".datapipeline.backends.artemis.."))))
                .check(classes);
    }

    /**
     * No resource, and no interface of one, references an analytics plugin.
     * <p>
     * A resource that stores what plugins compute is told what a table is, in the description the
     * plugin gave of it. It takes that description as data and knows nothing of plugins, so that
     * it stores a table whoever computed it.
     */
    @ArchTest
    static void resourcesDependOnNoAnalyticsPlugin(JavaClasses classes) {
        noClasses().that().resideInAnyPackage(
                        ROOT + ".datapipeline.api.resources..",
                        ROOT + ".datapipeline.resources..")
                .should().dependOnClassesThat().haveFullyQualifiedName(
                        ROOT + ".datapipeline.api.analytics.IAnalyticsPlugin")
                .orShould().dependOnClassesThat().haveFullyQualifiedName(
                        ROOT + ".datapipeline.api.analytics.AbstractAnalyticsPlugin")
                .check(classes);
    }

    /**
     * Every production class lives in one of the packages the graph describes.
     * <p>
     * The rules above name the packages a given package may <em>not</em> reference. A further
     * top-level package would appear in none of those lists and could therefore be referenced from
     * anywhere unnoticed — the graph would silently stop describing the system. This rule forces a
     * new package to be admitted to the graph before any code can live in it.
     */
    @ArchTest
    static void everyClassLivesInADeclaredTopLevelPackage(JavaClasses classes) {
        classes().should().resideInAnyPackage(
                        ROOT,
                        ROOT + ".cli..",
                        ROOT + ".compiler..",
                        ROOT + ".datapipeline..",
                        ROOT + ".node..",
                        ROOT + ".runtime..",
                        ROOT + ".util..")
                .check(classes);
    }

    /**
     * The top-level packages form no cycle.
     * <p>
     * While the rules above hold, this one cannot fail: the permitted graph is acyclic. It
     * guards a different moment — an edit to this class that adds an edge and closes a cycle
     * without anyone noticing.
     */
    @ArchTest
    static void topLevelPackagesAreFreeOfCycles(JavaClasses classes) {
        slices().matching(ROOT + ".(*)..")
                .should().beFreeOfCycles()
                .check(classes);
    }
}
