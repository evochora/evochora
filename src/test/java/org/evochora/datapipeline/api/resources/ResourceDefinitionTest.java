package org.evochora.datapipeline.api.resources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;

import org.evochora.datapipeline.api.resources.storage.IBatchStorageRead;
import org.evochora.util.ConfigReader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests that {@link ResourceDefinition} reads the entries of a block of resources, all of them or
 * the one of a given name, and builds a resource from its definition: the class is loaded, checked
 * against {@link IResource} and the interface the caller needs, and constructed with the name and
 * the settings, after its initializer where the caller builds it alone; every fault of building, of
 * the initializer included, is one exception whose message names the resource by its name.
 */
@Tag("unit")
class ResourceDefinitionTest {

    private static final String OWNER = "Command 'inspect'";

    /** A resource that keeps the name and the settings it was built with. */
    public static class RecordingResource implements IResource {
        private final String name;
        private final Config settings;

        public RecordingResource(String name, Config settings) {
            this.name = name;
            this.settings = settings;
        }

        Config settings() {
            return settings;
        }

        @Override
        public UsageState getUsageState(String usageType) {
            return UsageState.ACTIVE;
        }

        @Override
        public String getResourceName() {
            return name;
        }
    }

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
    static final List<String> EVENTS = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** An initializer that records that it ran, with the setting {@code mark} it was given. */
    public static class RecordingInitializer implements IResourceInitializer {
        @Override
        public void initialize(Config settings) {
            EVENTS.add("initialized " + settings.getString("mark"));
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
    void readsEveryEntryOfABlockInAlphabeticalOrderAndLeavesOutAnEntrySetToNull() {
        ConfigReader reader = ConfigReader.namedWithoutKeyCheck(OWNER, ConfigFactory.parseString("""
            resources {
              storage { class-name = "a.Storage", settings { rootDirectory = "/x" } }
              database {
                class-name = "a.Database"
                settings {}
                init { class-name = "an.Initializer", settings { directory = "/tmp" } }
              }
              gone = null
            }
            """));

        List<ResourceDefinition> definitions = ResourceDefinition.readEntries(reader, "resources");

        assertThat(definitions).extracting(ResourceDefinition::name).containsExactly("database", "storage");
        ResourceDefinition database = definitions.get(0);
        assertThat(database.className().name()).isEqualTo("a.Database");
        assertThat(database.settings().isEmpty()).isTrue();
        assertThat(database.initializer()).hasValueSatisfying(initializer -> {
            assertThat(initializer.className().name()).isEqualTo("an.Initializer");
            assertThat(initializer.settings().getString("directory")).isEqualTo("/tmp");
        });
        ResourceDefinition storage = definitions.get(1);
        assertThat(storage.className().name()).isEqualTo("a.Storage");
        assertThat(storage.settings().getString("rootDirectory")).isEqualTo("/x");
        assertThat(storage.initializer()).isEmpty();
    }

    @Test
    void readsTheOneEntryOfAGivenNameAndNoOther() {
        ConfigReader reader = ConfigReader.namedWithoutKeyCheck(OWNER, ConfigFactory.parseString("""
            resources {
              "a.storage" { class-name = "a.Storage", settings {} }
              faulty { colour = red }
              gone = null
            }
            """));

        assertThat(ResourceDefinition.readEntry(reader, "resources", "a.storage"))
            .hasValueSatisfying(definition -> assertThat(definition.className().name()).isEqualTo("a.Storage"));
        assertThat(ResourceDefinition.readEntry(reader, "resources", "absent")).isEmpty();
        assertThat(ResourceDefinition.readEntry(reader, "resources", "gone")).isEmpty();
    }

    @Test
    void anEntryThatCannotBeReadIsNamedAsTheResourceIsWhenItIsBuilt() {
        ConfigReader reader = ConfigReader.namedWithoutKeyCheck(OWNER, ConfigFactory.parseString("""
            resources {
              noSettings { class-name = "a.Storage" }
              unknownKey { class-name = "a.Storage", settings {}, colour = red }
              initWithoutClass { class-name = "a.Storage", settings {}, init { settings {} } }
            }
            """));

        assertThatThrownBy(() -> ResourceDefinition.readEntry(reader, "resources", "noSettings"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Resource 'noSettings': setting 'settings' is missing");
        assertThatThrownBy(() -> ResourceDefinition.readEntry(reader, "resources", "unknownKey"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith("Resource 'unknownKey': unknown setting 'colour'. Known settings: ");
        assertThatThrownBy(() -> ResourceDefinition.readEntry(reader, "resources", "initWithoutClass"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Resource 'initWithoutClass': setting 'init.class-name' is missing");
    }

    @Test
    void buildsTheResourceWithItsNameAndItsSettings() {
        ResourceDefinition definition = definition(RecordingResource.class.getName());

        IResource resource = definition.build();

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
        assertThatThrownBy(() -> definition("org.example.Missing").build())
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': setting 'class-name' names 'org.example.Missing', which is not found")
            .hasCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aClassThatIsNoResourceIsNamedWithTheResource() {
        assertThatThrownBy(() -> definition(NoResource.class.getName()).build())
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
    void aClassWithoutTheConstructorOfAResourceIsADefectOfTheClassAndNoFaultOfTheEntry() {
        assertThatThrownBy(() -> definition(ResourceWithoutConstructor.class.getName()).build())
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessageContaining(ResourceWithoutConstructor.class.getName())
            .hasCauseInstanceOf(NoSuchMethodException.class);
        assertThatThrownBy(() -> withInitializer(InitializerWithoutConstructor.class.getName()).runInitializer())
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessageContaining(InitializerWithoutConstructor.class.getName())
            .hasCauseInstanceOf(NoSuchMethodException.class);
    }

    @Test
    void aConstructorThatFailsGivesItsMessageOnOneLineAndIsTheCause() {
        assertThatThrownBy(() -> definition(ConstructionFailingResource.class.getName()).build())
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': cannot build storage second line")
            .hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void aConstructorThatFailsWithoutAMessageIsNamedByTheClassOfItsFailure() {
        assertThatThrownBy(() -> definition(SilentlyFailingResource.class.getName()).build())
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': UnsupportedOperationException");
    }

    @Test
    void aSingleResourceIsBuiltAfterItsInitializerRan() {
        EVENTS.clear();
        ResourceDefinition definition = read(BuildRecordingResource.class.getName(),
            "init { class-name = \"" + RecordingInitializer.class.getName() + "\", settings { mark = first } }");

        definition.initializeAndBuild(IResource.class);

        assertThat(EVENTS).containsExactly("initialized first", "built storage");
    }

    @Test
    void withoutAnInitializerRunningItDoesNothing() {
        EVENTS.clear();

        definition(RecordingResource.class.getName()).runInitializer();

        assertThat(EVENTS).isEmpty();
    }

    @Test
    void anInitializerThatCannotBeRunIsNamedWithTheResource() {
        assertThatThrownBy(() -> withInitializer("org.example.NoInitializer").runInitializer())
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': setting 'init.class-name' names 'org.example.NoInitializer', which is not found");
        assertThatThrownBy(() -> withInitializer(NoResource.class.getName()).runInitializer())
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': setting 'init.class-name' names '" + NoResource.class.getName()
                + "', which does not implement " + IResourceInitializer.class.getName());
        assertThatThrownBy(() -> withInitializer(FailingInitializer.class.getName()).initializeAndBuild(IResource.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': initializer: test-induced initializer failure");
    }

    @Test
    void tellsWithoutBuildingWhetherTheClassImplementsAnInterface() {
        EVENTS.clear();
        ResourceDefinition definition = definition(BuildRecordingResource.class.getName());

        assertThat(definition.implementsInterface(IResource.class)).isTrue();
        assertThat(definition.implementsInterface(IBatchStorageRead.class)).isFalse();
        assertThat(EVENTS).as("nothing was built").isEmpty();
        assertThatThrownBy(() -> definition("org.example.Missing").implementsInterface(IResource.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("Resource 'storage': setting 'class-name' names 'org.example.Missing', which is not found");
    }

    /** A definition of a recording resource whose initializer is of the given class. */
    private static ResourceDefinition withInitializer(String initializerClass) {
        return read(RecordingResource.class.getName(), "init { class-name = \"" + initializerClass + "\", settings {} }");
    }

    /** A definition of the given class with the settings {@code size = 3} and no initializer. */
    private static ResourceDefinition definition(String className) {
        return read(className, "");
    }

    /** The definition of the resource {@code storage}, read from an entry with the settings {@code size = 3}. */
    private static ResourceDefinition read(String className, String initializer) {
        return ResourceDefinition.readEntry(ConfigReader.namedWithoutKeyCheck(OWNER, ConfigFactory.parseString(
            "resources.storage { class-name = \"" + className + "\", settings { size = 3 }\n" + initializer + " }")),
            "resources", "storage").orElseThrow();
    }
}
