package org.evochora.datapipeline.api.resources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ResourceDefinition} builds one resource, all of a list, or those of a list whose
 * class has the interfaces asked for: the class is loaded, checked against {@link IResource}
 * and the interfaces the caller needs, and constructed with the name and the settings, always after
 * its initializer, which runs once in the process; every fault of building, of the initializer included, is one exception whose
 * message names the resource by its name.
 */
@Tag("unit")
class ResourceDefinitionTest {

    private static final String OWNER = "Command 'inspect'";

    /** A resource whose construction fails with a message over two lines and a cause of its own. */
    public static class ConstructionFailingResource extends RecordingResource {
        public ConstructionFailingResource(String name, Config settings) {
            super(name, settings);
            throw new IllegalStateException("cannot build " + name + "\nsecond line", new IOException("test-induced root cause"));
        }
    }

    /** A resource whose construction fails with an exception that carries no message. */
    public static class SilentlyFailingResource extends RecordingResource {
        public SilentlyFailingResource(String name, Config settings) {
            super(name, settings);
            throw new UnsupportedOperationException();
        }
    }

    /** A resource without the constructor {@code (String, Config)}. */
    public static class ResourceWithoutConstructor extends RecordingResource {
        public ResourceWithoutConstructor(String name) {
            super(name, ConfigFactory.empty());
        }
    }

    /** A class that is no resource. */
    public static class NoResource {
        public NoResource(String name, Config settings) {
        }
    }

    /** What the recording parts of a test did, in the order they did it. */
    static final List<String> EVENTS = new CopyOnWriteArrayList<>();

    /**
     * An initializer that records that it ran, with the setting {@code mark} it was given. A class of
     * initializer runs once in the process, so a test that looks for one takes a class of its own.
     */
    public abstract static class RecordingInitializer implements IResourceInitializer {
        @Override
        public void initialize(Config settings) {
            EVENTS.add("initialized " + settings.getString("mark"));
        }
    }

    /** The initializer of a resource built alone. */
    public static class InitializerOfASingleResource extends RecordingInitializer {
    }

    /** The initializer of a resource that is passed over. */
    public static class InitializerOfAResourcePassedOver extends RecordingInitializer {
    }

    /** The initializer of two resources built in one call. */
    public static class InitializerOfTwoResourcesOfOneCall extends RecordingInitializer {
    }

    /** The initializer of two resources of a list built by their interfaces. */
    public static class InitializerOfTwoResourcesWithInterfaces extends RecordingInitializer {
    }

    /** The initializer of resources built in separate calls. */
    public static class InitializerOfTwoCalls extends RecordingInitializer {
    }

    /** The initializer of the last resource of a list. */
    public static class InitializerOfTheLastResource extends RecordingInitializer {
    }

    /** The initializer of resources built by several threads. */
    public static class InitializerOfManyThreads extends RecordingInitializer {
    }

    /** An initializer that records every attempt to run it and fails at the first. */
    public static class InitializerThatFailsOnce implements IResourceInitializer {
        private static final AtomicBoolean FAILED = new AtomicBoolean();

        @Override
        public void initialize(Config settings) {
            EVENTS.add("attempted");
            if (!FAILED.getAndSet(true)) {
                throw new IllegalStateException("test-induced failure of the first run");
            }
        }
    }

    /** An initializer that fails when it runs. */
    public static class FailingInitializer implements IResourceInitializer {
        @Override
        public void initialize(Config settings) {
            throw new IllegalStateException("test-induced initializer failure");
        }
    }

    /** A resource that records that it was built. */
    public static class BuildRecordingResource extends RecordingResource {
        public BuildRecordingResource(String name, Config settings) {
            super(name, settings);
            EVENTS.add("built " + name);
        }
    }

    /** A resource that records that it was built and that it was closed. */
    public static class CloseRecordingResource extends BuildRecordingResource implements AutoCloseable {
        public CloseRecordingResource(String name, Config settings) {
            super(name, settings);
        }

        @Override
        public void close() throws IOException {
            EVENTS.add("closed " + getResourceName());
        }
    }

    /** An initializer without the constructor the definition calls. */
    public static class InitializerWithoutConstructor implements IResourceInitializer {
        /**
         * Creates the initializer.
         *
         * @param mark not used
         */
        public InitializerWithoutConstructor(String mark) {
            // Nothing to set up
        }

        @Override
        public void initialize(Config settings) {
            // Never reached: the definition cannot construct it
        }
    }

    @Test
    void buildsTheResourceWithItsNameAndItsSettings() {
        ResourceDefinition definition = definition(RecordingResource.class.getName());

        IResource resource = definition.build(IResource.class);

        assertThat(resource).isInstanceOf(RecordingResource.class);
        assertThat(resource.getResourceName()).isEqualTo("storage");
        assertThat(((RecordingResource) resource).settings().getInt("size")).isEqualTo(3);
    }

    @Test
    void buildsTheResourceAsTheInterfaceTheCallerNeeds() {
        RecordingResource resource = definition(RecordingResource.class.getName()).build(RecordingResource.class);

        assertThat(resource.getResourceName()).isEqualTo("storage");
    }

    @Test
    void aClassThatIsNotFoundIsNamedWithTheResource() {
        assertThatThrownBy(() -> definition("org.example.Missing").build(IResource.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': setting 'class-name' names 'org.example.Missing', which is not found")
            .hasCauseInstanceOf(InvalidConfigurationException.class);
    }

    @Test
    void aClassThatIsNoResourceIsNamedWithTheResource() {
        assertThatThrownBy(() -> definition(NoResource.class.getName()).build(IResource.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': setting 'class-name' names '" + NoResource.class.getName()
                + "', which does not implement " + IResource.class.getName());
    }

    @Test
    void aClassThatIsNoResourceIsAFaultOfTheClassNameWhateverInterfaceTheCallerNeeds() {
        assertThatThrownBy(() -> definition(NoResource.class.getName()).build(IBatchStorageRead.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': setting 'class-name' names '" + NoResource.class.getName()
                + "', which does not implement " + IResource.class.getName());
    }

    @Test
    void aResourceThatIsNotTheInterfaceTheCallerNeedsIsNamedWithTheResource() {
        assertThatThrownBy(() -> definition(RecordingResource.class.getName()).build(IBatchStorageRead.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': does not implement IBatchStorageRead");
    }

    @Test
    void ofSeveralInterfacesTheFirstTheResourceLacksIsNamed() {
        ResourceDefinition definition = definition(RecordingResource.class.getName());

        assertThat(definition.build(IResource.class, RecordingResource.class).getResourceName()).isEqualTo("storage");
        assertThatThrownBy(() -> definition.build(IResource.class, IBatchStorageRead.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': does not implement IBatchStorageRead");
        assertThatThrownBy(() -> definition.build(IResource.class, AutoCloseable.class, IBatchStorageRead.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': does not implement AutoCloseable");
    }

    @Test
    void aClassWithoutTheConstructorOfAResourceIsADefectOfTheClassAndNoFaultOfTheEntry() {
        assertThatThrownBy(() -> definition(ResourceWithoutConstructor.class.getName()).build(IResource.class))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessageContaining(ResourceWithoutConstructor.class.getName())
            .hasCauseInstanceOf(NoSuchMethodException.class);
        assertThatThrownBy(() -> withInitializer(InitializerWithoutConstructor.class.getName()).build(IResource.class))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessageContaining(InitializerWithoutConstructor.class.getName())
            .hasCauseInstanceOf(NoSuchMethodException.class);
    }

    @Test
    void aConstructorThatFailsGivesItsMessageOnOneLineAndIsTheCause() {
        assertThatThrownBy(() -> definition(ConstructionFailingResource.class.getName()).build(IResource.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': cannot build storage second line")
            .hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void aConstructorThatFailsWithoutAMessageIsNamedByTheClassOfItsFailure() {
        assertThatThrownBy(() -> definition(SilentlyFailingResource.class.getName()).build(IResource.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': UnsupportedOperationException");
    }

    @Test
    void aSingleResourceIsBuiltAfterItsInitializerRan() {
        EVENTS.clear();
        ResourceDefinition definition = read(BuildRecordingResource.class.getName(),
            initializer(InitializerOfASingleResource.class.getName(), "first"));

        definition.build(IResource.class);

        assertThat(EVENTS).containsExactly("initialized first", "built storage");
    }

    @Test
    void withoutAnInitializerTheResourceIsBuiltAndNothingElseHappens() {
        EVENTS.clear();

        definition(BuildRecordingResource.class.getName()).build(IResource.class);

        assertThat(EVENTS).containsExactly("built storage");
    }

    @Test
    void anInitializerThatCannotBeRunIsNamedWithTheResource() {
        assertThatThrownBy(() -> withInitializer("org.example.NoInitializer").build(IResource.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': setting 'init.class-name' names 'org.example.NoInitializer', which is not found");
        assertThatThrownBy(() -> withInitializer(NoResource.class.getName()).build(IResource.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': setting 'init.class-name' names '" + NoResource.class.getName()
                + "', which does not implement " + IResourceInitializer.class.getName());
        assertThatThrownBy(() -> withInitializer(FailingInitializer.class.getName()).build(IResource.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': initializer: test-induced initializer failure");
    }

    @Test
    void anInitializerThatFailsKeepsTheClassOfTheResourceFromBeingLoaded() {
        ResourceDefinition definition = read("org.example.Missing", initializer(FailingInitializer.class.getName(), "any"));

        assertThatThrownBy(() -> definition.build(IResource.class))
            .hasMessage("Resource 'storage': initializer: test-induced initializer failure");
        assertThatThrownBy(() -> ResourceDefinition.buildAll(List.of(definition), new HashMap<>(), IResource.class, AutoCloseable.class))
            .hasMessage("Resource 'storage': initializer: test-induced initializer failure");
        assertThatThrownBy(() -> ResourceDefinition.buildAll(List.of(definition), new HashMap<>()))
            .hasMessage("Resource 'storage': initializer: test-induced initializer failure");
    }

    @Test
    void ofAListTheResourcesWithEveryInterfaceAreBuiltAndTheOthersPassedOver() {
        EVENTS.clear();

        Map<String, RecordingResource> built = new LinkedHashMap<>();
        ResourceDefinition.buildAll(List.of(
            read("c", CloseRecordingResource.class.getName(), ""),
            read("b", BuildRecordingResource.class.getName(), ""),
            read("a", CloseRecordingResource.class.getName(), "")), built, RecordingResource.class, AutoCloseable.class);

        assertThat(built.keySet()).as("in the order of the list").containsExactly("c", "a");
        assertThat(built).allSatisfy((name, resource) -> {
            assertThat(resource).isInstanceOf(CloseRecordingResource.class);
            assertThat(resource.getResourceName()).isEqualTo(name);
        });
        assertThat(EVENTS).as("b was not built").containsExactly("built c", "built a");
    }

    @Test
    void withoutAResourceThatHasTheInterfacesNothingIsBuiltButTheInitializerRan() {
        EVENTS.clear();
        List<ResourceDefinition> definitions = List.of(read(BuildRecordingResource.class.getName(),
            initializer(InitializerOfAResourcePassedOver.class.getName(), "first")));
        Map<String, IBatchStorageRead> storages = new HashMap<>();
        Map<String, IResource> resources = new HashMap<>();

        ResourceDefinition.buildAll(definitions, storages, IBatchStorageRead.class);
        ResourceDefinition.buildAll(definitions, resources, IResource.class, RecordingResource.class, IBatchStorageRead.class);

        assertThat(storages).isEmpty();
        assertThat(resources).isEmpty();
        assertThat(EVENTS).as("nothing was built").containsExactly("initialized first");
    }

    @Test
    void aClassThatIsNoResourceOrIsNotFoundIsAFaultAndIsNotPassedOver() {
        assertThatThrownBy(() -> ResourceDefinition.buildAll(List.of(definition(NoResource.class.getName())),
                new HashMap<>(), IBatchStorageRead.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': setting 'class-name' names '" + NoResource.class.getName()
                + "', which does not implement " + IResource.class.getName());
        assertThatThrownBy(() -> ResourceDefinition.buildAll(List.of(definition("org.example.Missing")),
                new HashMap<>(), IBatchStorageRead.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': setting 'class-name' names 'org.example.Missing', which is not found");
    }

    @Test
    void anInitializerOfTwoResourcesOfOneCallRunsOnceWithTheSettingsOfTheFirst() {
        EVENTS.clear();
        Map<String, IResource> built = new LinkedHashMap<>();
        ResourceDefinition.buildAll(twoResourcesWith(InitializerOfTwoResourcesOfOneCall.class), built);

        assertThat(EVENTS).containsExactly("initialized of-b", "built b", "built a");
        assertThat(built.keySet()).as("in the order of the list").containsExactly("b", "a");
        assertThat(built).allSatisfy((name, resource) -> assertThat(resource.getResourceName()).isEqualTo(name));

        EVENTS.clear();
        ResourceDefinition.buildAll(twoResourcesWith(InitializerOfTwoResourcesWithInterfaces.class), new HashMap<>(),
            IResource.class, RecordingResource.class);
        assertThat(EVENTS).containsExactly("initialized of-b", "built b", "built a");
    }

    @Test
    void anInitializerThatRanDoesNotRunAgainInALaterCall() {
        EVENTS.clear();
        List<ResourceDefinition> definitions = twoResourcesWith(InitializerOfTwoCalls.class);

        definitions.get(0).build(IResource.class);
        definitions.get(1).build(IResource.class);
        ResourceDefinition.buildAll(definitions, new HashMap<>());

        assertThat(EVENTS).containsExactly("initialized of-b", "built b", "built a", "built b", "built a");
    }

    @Test
    void anInitializerRunsRightBeforeItsResourceAndNotBeforeTheOnesAheadOfIt() {
        EVENTS.clear();

        ResourceDefinition.buildAll(List.of(
            read("a", BuildRecordingResource.class.getName(), ""),
            read("b", BuildRecordingResource.class.getName(), ""),
            read("c", BuildRecordingResource.class.getName(), initializer(InitializerOfTheLastResource.class.getName(), "of-c"))),
            new HashMap<>());

        assertThat(EVENTS).containsExactly("built a", "built b", "initialized of-c", "built c");
    }

    @Test
    void anInitializerThatFailedRunsAgainForTheNextResourceBuiltUntilItSucceeds() {
        EVENTS.clear();
        ResourceDefinition definition = read(BuildRecordingResource.class.getName(),
            initializer(InitializerThatFailsOnce.class.getName(), "any"));

        assertThatThrownBy(() -> definition.build(IResource.class))
            .hasMessage("Resource 'storage': initializer: test-induced failure of the first run");
        definition.build(IResource.class);
        definition.build(IResource.class);

        assertThat(EVENTS).containsExactly("attempted", "attempted", "built storage", "built storage");
    }

    @Test
    void anInitializerRunsOnceAndFirstWhereSeveralThreadsBuild() throws Exception {
        EVENTS.clear();
        int threads = 8;
        ResourceDefinition definition = read(BuildRecordingResource.class.getName(),
            initializer(InitializerOfManyThreads.class.getName(), "once"));
        CyclicBarrier start = new CyclicBarrier(threads);
        List<Callable<IResource>> builds = Collections.nCopies(threads, () -> {
            start.await();
            return definition.build(IResource.class);
        });

        try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
            for (Future<IResource> build : executor.invokeAll(builds)) {
                build.get();
            }
        }

        assertThat(EVENTS).hasSize(threads + 1).startsWith("initialized once");
        assertThat(EVENTS.subList(1, threads + 1)).containsOnly("built storage");
    }

    @Test
    void afterAFailureTheResourcesBuiltBeforeItAreHandedOverUnclosedAndTheOnesAfterItAreNotBuilt() {
        EVENTS.clear();
        Map<String, IResource> built = new LinkedHashMap<>();

        assertThatThrownBy(() -> ResourceDefinition.buildAll(List.of(
                read("a", CloseRecordingResource.class.getName(), ""),
                read("b", BuildRecordingResource.class.getName(), ""),
                read("c", ConstructionFailingResource.class.getName(), ""),
                read("d", CloseRecordingResource.class.getName(), "")), built))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'c': cannot build c second line");
        assertThat(built.keySet()).containsExactly("a", "b");
        assertThat(EVENTS).containsExactly("built a", "built b");
    }

    /** The resources {@code b} and {@code a}, which name the same initializer and give it settings of their own. */
    private static List<ResourceDefinition> twoResourcesWith(Class<? extends IResourceInitializer> type) {
        return List.of(
            read("b", BuildRecordingResource.class.getName(), initializer(type.getName(), "of-b")),
            read("a", BuildRecordingResource.class.getName(), initializer(type.getName(), "of-a")));
    }

    /** A definition of a recording resource whose initializer is of the given class. */
    private static ResourceDefinition withInitializer(String initializerClass) {
        return read(RecordingResource.class.getName(), initializer(initializerClass, "any"));
    }

    /** The block {@code init} of an entry: an initializer of the given class with the setting {@code mark}. */
    private static String initializer(String className, String mark) {
        return "init { class-name = \"" + className + "\", settings { mark = " + mark + " } }";
    }

    /** A definition of the given class with the settings {@code size = 3} and no initializer. */
    private static ResourceDefinition definition(String className) {
        return read(className, "");
    }

    /** The definition of the resource {@code storage}, read from an entry with the settings {@code size = 3}. */
    private static ResourceDefinition read(String className, String initializer) {
        return read("storage", className, initializer);
    }

    /** The definition of the resource of the given name, read from an entry with the settings {@code size = 3}. */
    private static ResourceDefinition read(String name, String className, String initializer) {
        ConfigReader reader = ConfigReader.namedWithoutKeyCheck(OWNER, ConfigFactory.parseString("resources." + name
            + " { class-name = \"" + className + "\", settings { size = 3 }\n" + initializer + " }"));
        return new ResourceDefinition(name, ResourceDefinition.Settings.read(reader, "resources", name).orElseThrow());
    }
}
