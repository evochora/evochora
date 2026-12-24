package org.evochora.datapipeline.api.resources;

import com.typesafe.config.Config;

/**
 * Sets something up for the whole process before a library is loaded for the first time.
 * <p>
 * Use it for configuration of the process that must happen early, such as a system property a driver
 * reads when it is loaded (e.g. H2's temp directory, which H2 reads once, when its driver is loaded).
 * <p>
 * <strong>The rule:</strong> the initializer of a resource runs once in the process, before the class
 * of that resource is loaded. It is named in the {@code init} block of the resource, and the rule
 * holds for whoever builds the resource:
 * <ul>
 *   <li>It runs right before the resource that needs it first, with the settings that resource gives
 *       it, and not before a resource that does not name it.</li>
 *   <li>Where several resources name the same class, it does not run again for the later ones, and
 *       the settings they give it are not used.</li>
 *   <li>If it fails, the resource is not built, and it counts as not run: the next resource built
 *       that names it runs it again.</li>
 * </ul>
 * <p>
 * <strong>Example configuration:</strong>
 * <pre>{@code
 * pipeline {
 *   resources {
 *     batch-topic {
 *       init {
 *         class-name = "org.evochora.datapipeline.resources.database.H2Initializer"
 *         settings = ${shared.database}
 *       }
 *       class-name = "org.evochora.datapipeline.resources.topics.H2TopicResource"
 *       settings = ${shared.database} { ... }
 *     }
 *   }
 * }
 * }</pre>
 * <p>
 * <strong>Thread Safety:</strong> initializers run one at a time, in the thread that builds the
 * resource. They do not need to be thread-safe.
 */
public interface IResourceInitializer {

    /**
     * Sets up what the class of the resource needs. Called once in the process, before the class of the
     * first resource that names this initializer is loaded; called again only after it failed.
     * <p>
     * Use this method for early system-level configuration such as:
     * <ul>
     *   <li>Setting system properties that drivers read at load time</li>
     *   <li>Creating required directories</li>
     *   <li>Registering JDBC drivers</li>
     * </ul>
     * <p>
     * An unchecked exception ends the building of the resource, and its message is reported with the
     * name of the resource.
     *
     * @param settings the block {@code init.settings} of the resource; may be empty
     */
    void initialize(Config settings);
}
