package org.evochora.datapipeline.resources.database.h2;

import com.typesafe.config.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Abstract base class for H2 environment storage strategies.
 * <p>
 * Enforces constructor contract: All strategies MUST accept Config parameter.
 * <p>
 * Provides common infrastructure:
 * <ul>
 *   <li>Config settings access (protected final)</li>
 *   <li>Logger instance (protected final)</li>
 * </ul>
 * <p>
 * <strong>Rationale:</strong> Ensures all strategies can be instantiated via reflection
 * with consistent constructor signature. The compiler enforces that subclasses call
 * super(settings), preventing runtime errors from missing constructors.
 */
public abstract class AbstractH2EnvStorageStrategy implements IH2EnvStorageStrategy {
    
    /** Logger bound to the concrete strategy class, so log output carries the subclass name rather than this base class. */
    protected final Logger log = LoggerFactory.getLogger(getClass());
    /** Strategy configuration handed in at construction; never null, may be empty. */
    protected final Config settings;
    
    /**
     * Creates storage strategy with configuration.
     * <p>
     * <strong>Subclass Requirement:</strong> All subclasses MUST call super(settings).
     * The compiler enforces this.
     * 
     * @param settings Strategy configuration (may be empty, never null)
     */
    protected AbstractH2EnvStorageStrategy(Config settings) {
        this.settings = java.util.Objects.requireNonNull(settings, "settings cannot be null");
    }
    
    // createTables() and writeTicks() remain abstract - too strategy-specific
}


