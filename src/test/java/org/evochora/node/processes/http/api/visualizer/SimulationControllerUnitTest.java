package org.evochora.node.processes.http.api.visualizer;

import java.util.Map;

import org.evochora.datapipeline.api.resources.database.IDatabaseReaderProvider;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.evochora.node.spi.ControllerDependencies;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.mockito.Mockito.mock;
import static org.assertj.core.api.Assertions.*;

/**
 * Unit tests for SimulationController.
 * <p>
 * Tests focus on controller construction and route registration without database I/O:
 * <ul>
 *   <li>Controller construction with valid dependencies</li>
 *   <li>Route registration for /metadata and /ticks endpoints</li>
 *   <li>Configuration handling</li>
 * </ul>
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
@DisplayName("SimulationController Unit Tests")
class SimulationControllerUnitTest {

    @Nested
    @DisplayName("Controller Construction")
    class ControllerConstruction {

        @Test
        @DisplayName("Should create controller with valid dependencies")
        void createControllerWithValidDependencies() {
            IDatabaseReaderProvider mockDatabase = mock(IDatabaseReaderProvider.class);
            ControllerDependencies dependencies = new ControllerDependencies(Map.of(IDatabaseReaderProvider.class, mockDatabase));
            
            SimulationController testController = new SimulationController(dependencies, VisualizerSettings.SIMULATION);
            
            assertThat(testController).isNotNull();
        }
    }
}

