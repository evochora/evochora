package org.evochora.cli;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;

import org.evochora.datapipeline.api.resources.IResource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Tests of {@link CliResourceFactory}: the commands that build a resource print only the message
 * of the factory's failure, so that message has to carry what the resource reported.
 */
@Tag("unit")
class CliResourceFactoryTest {

    /** A resource whose construction fails with a cause wrapped in a failure of its own. */
    public static class ConstructionFailingResource implements IResource {
        public ConstructionFailingResource(String name, Config options) {
            throw new IllegalStateException("cannot build " + name, new IOException("test-induced root cause"));
        }

        @Override
        public UsageState getUsageState(String usageType) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getResourceName() {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    void theFailureOfAResourceCarriesTheResourcesMessageAndItsCause() {
        Config config = ConfigFactory.parseString(
            "className = \"" + ConstructionFailingResource.class.getName() + "\"");

        assertThatThrownBy(() -> CliResourceFactory.create("storage", IResource.class, config))
            .hasMessage("Failed to create resource 'storage' with class " + ConstructionFailingResource.class.getName()
                + ": cannot build storage");
    }
}
