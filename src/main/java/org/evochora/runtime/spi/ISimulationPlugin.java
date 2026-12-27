package org.evochora.runtime.spi;

/**
 * Base interface of the plugins a simulation runs.
 * <p>
 * It is sealed: a plugin implements at least one of the four interfaces it permits, each of which
 * names a point of a tick, and may implement several. {@link SimulationPluginDefinition} builds a
 * plugin from the configuration, and {@link org.evochora.runtime.Simulation#addPlugin} calls it at
 * every point it implements.
 * </p>
 * <p>
 * All plugins must implement {@link ISerializable} to support simulation checkpointing
 * and resume. Stateless plugins should return an empty byte array from {@code saveState()}.
 * </p>
 * <p>
 * Implementations must provide a public constructor with signature:
 * {@code (IRandomProvider rng, com.typesafe.config.Config settings)}
 * </p>
 */
public sealed interface ISimulationPlugin extends ISerializable
    permits ITickPlugin, IInstructionInterceptor, IDeathHandler, IBirthHandler {
}
