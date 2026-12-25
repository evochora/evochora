package org.evochora.node.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests that {@link ControllerDependencies} hands out the object of a type, and that a type without an
 * object ends the start with a message that names the type and the setting.
 */
@Tag("unit")
class ControllerDependenciesTest {

    private final ControllerDependencies dependencies = new ControllerDependencies(Map.of(CharSequence.class, "runs"));

    @Test
    void givesTheObjectOfAType() {
        assertThat(dependencies.get(CharSequence.class)).isEqualTo("runs");
    }

    @Test
    void aTypeWithoutAnObjectIsAKnownCauseThatDoesNotNameTheController() {
        assertThatThrownBy(() -> dependencies.get(Runnable.class))
            .isInstanceOfSatisfying(ProcessStartException.class, e -> assertThat(e.namesEntry()).isFalse())
            .hasMessage("needs java.lang.Runnable, which setting 'resource-bindings' does not bind to a resource");
    }
}
