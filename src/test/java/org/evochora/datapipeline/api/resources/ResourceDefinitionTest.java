package org.evochora.datapipeline.api.resources;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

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

    @Test
    void readsEveryEntryOfABlockInAlphabeticalOrderAndLeavesOutAnEntrySetToNull() {
        ConfigReader reader = new ConfigReader(OWNER, ConfigFactory.parseString("""
            resources {
              storage { className = "a.Storage", settings { rootDirectory = "/x" } }
              database {
                className = "a.Database"
                settings {}
                init { className = "an.Initializer", settings { directory = "/tmp" } }
              }
              gone = null
            }
            """));

        List<ResourceDefinition> definitions = ResourceDefinition.readEntries(reader, OWNER, "resources");

        assertThat(definitions).extracting(ResourceDefinition::name).containsExactly("database", "storage");
        ResourceDefinition database = definitions.get(0);
        assertThat(database.className()).isEqualTo("a.Database");
        assertThat(database.settings().isEmpty()).isTrue();
        assertThat(database.initializer()).hasValueSatisfying(initializer -> {
            assertThat(initializer.className()).isEqualTo("an.Initializer");
            assertThat(initializer.settings().getString("directory")).isEqualTo("/tmp");
        });
        ResourceDefinition storage = definitions.get(1);
        assertThat(storage.className()).isEqualTo("a.Storage");
        assertThat(storage.settings().getString("rootDirectory")).isEqualTo("/x");
        assertThat(storage.initializer()).isEmpty();
    }

    @Test
    void readsTheOneEntryOfAGivenNameAndNoOther() {
        ConfigReader reader = new ConfigReader(OWNER, ConfigFactory.parseString("""
            resources {
              "a.storage" { className = "a.Storage", settings {} }
              faulty { colour = red }
              gone = null
            }
            """));

        assertThat(ResourceDefinition.readEntry(reader, OWNER, "resources", "a.storage"))
            .hasValueSatisfying(definition -> assertThat(definition.className()).isEqualTo("a.Storage"));
        assertThat(ResourceDefinition.readEntry(reader, OWNER, "resources", "absent")).isEmpty();
        assertThat(ResourceDefinition.readEntry(reader, OWNER, "resources", "gone")).isEmpty();
    }

    @Test
    void anEntryThatCannotBeReadIsNamedWithTheOwnerAndTheResource() {
        ConfigReader reader = new ConfigReader(OWNER, ConfigFactory.parseString("""
            resources {
              noSettings { className = "a.Storage" }
              unknownKey { className = "a.Storage", settings {}, colour = red }
              initWithoutClass { className = "a.Storage", settings {}, init { settings {} } }
            }
            """));

        assertThatThrownBy(() -> ResourceDefinition.readEntry(reader, OWNER, "resources", "noSettings"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ", resource 'noSettings': setting 'settings' is missing");
        assertThatThrownBy(() -> ResourceDefinition.readEntry(reader, OWNER, "resources", "unknownKey"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageStartingWith(OWNER + ", resource 'unknownKey': unknown setting 'colour' (");
        assertThatThrownBy(() -> ResourceDefinition.readEntry(reader, OWNER, "resources", "initWithoutClass"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage(OWNER + ", resource 'initWithoutClass': setting 'init.className' is missing");
    }

    @Test
    void buildsTheResourceWithItsNameAndItsSettings() {
        ResourceDefinition definition = definition("storage", RecordingResource.class.getName());

        IResource resource = definition.build();

        assertThat(resource).isInstanceOf(RecordingResource.class);
        assertThat(resource.getResourceName()).isEqualTo("storage");
        assertThat(((RecordingResource) resource).settings().getInt("size")).isEqualTo(3);
    }

    @Test
    void buildsTheResourceAsTheInterfaceTheCallerNeeds() {
        RecordingResource resource = definition("storage", RecordingResource.class.getName()).build(RecordingResource.class);

        assertThat(resource.getResourceName()).isEqualTo("storage");
    }

    @Test
    void aClassThatIsNotFoundIsNamedWithTheResource() {
        assertThatThrownBy(() -> definition("storage", "org.example.Missing").build())
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("resource 'storage' cannot be built: class org.example.Missing is not found")
            .hasCauseInstanceOf(ClassNotFoundException.class);
    }

    @Test
    void aClassThatIsNoResourceIsNamedWithTheResource() {
        assertThatThrownBy(() -> definition("storage", NoResource.class.getName()).build())
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("resource 'storage' cannot be built: class " + NoResource.class.getName()
                + " does not implement " + IResource.class.getName());
    }

    @Test
    void aResourceThatIsNotTheInterfaceTheCallerNeedsIsNamedWithTheResource() {
        assertThatThrownBy(() -> definition("storage", RecordingResource.class.getName()).build(IBatchStorageRead.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("resource 'storage' cannot be built: class " + RecordingResource.class.getName()
                + " does not implement " + IBatchStorageRead.class.getName());
    }

    @Test
    void aClassWithoutTheConstructorOfAResourceIsNamedWithTheResource() {
        assertThatThrownBy(() -> definition("storage", ResourceWithoutConstructor.class.getName()).build())
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("resource 'storage' cannot be built: class " + ResourceWithoutConstructor.class.getName()
                + " has no constructor (String, Config)");
    }

    @Test
    void aConstructorThatFailsGivesItsMessageOnOneLineAndIsTheCause() {
        assertThatThrownBy(() -> definition("storage", ConstructionFailingResource.class.getName()).build())
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("resource 'storage' cannot be built: cannot build storage second line")
            .hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void aConstructorThatFailsWithoutAMessageIsNamedByTheClassOfItsFailure() {
        assertThatThrownBy(() -> definition("storage", SilentlyFailingResource.class.getName()).build())
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("resource 'storage' cannot be built: UnsupportedOperationException");
    }

    @Test
    void aSingleResourceIsBuiltAfterItsInitializerRan() {
        EVENTS.clear();
        ResourceDefinition definition = new ResourceDefinition("storage", BuildRecordingResource.class.getName(),
            ConfigFactory.empty(), Optional.of(new ResourceDefinition.Initializer(RecordingInitializer.class.getName(),
                ConfigFactory.parseString("mark = first"))));

        definition.initializeAndBuild(IResource.class);

        assertThat(EVENTS).containsExactly("initialized first", "built storage");
    }

    @Test
    void withoutAnInitializerRunningItDoesNothing() {
        EVENTS.clear();

        definition("storage", RecordingResource.class.getName()).runInitializer();

        assertThat(EVENTS).isEmpty();
    }

    @Test
    void anInitializerThatCannotBeRunIsNamedWithTheResource() {
        assertThatThrownBy(() -> withInitializer("org.example.NoInitializer").runInitializer())
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("resource 'storage': its initializer cannot be run: class org.example.NoInitializer is not found");
        assertThatThrownBy(() -> withInitializer(NoResource.class.getName()).runInitializer())
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("resource 'storage': its initializer cannot be run: class " + NoResource.class.getName()
                + " does not implement " + IResourceInitializer.class.getName());
        assertThatThrownBy(() -> withInitializer(FailingInitializer.class.getName()).initializeAndBuild(IResource.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("resource 'storage': its initializer cannot be run: test-induced initializer failure");
    }

    @Test
    void tellsWithoutBuildingWhetherTheClassImplementsAnInterface() {
        EVENTS.clear();
        ResourceDefinition definition = definition("storage", BuildRecordingResource.class.getName());

        assertThat(definition.implementsInterface(IResource.class)).isTrue();
        assertThat(definition.implementsInterface(IBatchStorageRead.class)).isFalse();
        assertThat(EVENTS).as("nothing was built").isEmpty();
        assertThatThrownBy(() -> definition("storage", "org.example.Missing").implementsInterface(IResource.class))
            .isInstanceOf(ResourceBuildException.class)
            .hasMessage("resource 'storage' cannot be built: class org.example.Missing is not found");
    }

    /** A definition of a recording resource whose initializer is of the given class. */
    private static ResourceDefinition withInitializer(String initializerClass) {
        return new ResourceDefinition("storage", RecordingResource.class.getName(), ConfigFactory.empty(),
            Optional.of(new ResourceDefinition.Initializer(initializerClass, ConfigFactory.empty())));
    }

    /** A definition of the given class with the settings {@code size = 3} and no initializer. */
    private static ResourceDefinition definition(String name, String className) {
        return new ResourceDefinition(name, className, ConfigFactory.parseString("size = 3"), Optional.empty());
    }
}
