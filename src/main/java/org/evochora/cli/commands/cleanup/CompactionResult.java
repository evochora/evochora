package org.evochora.cli.commands.cleanup;

/**
 * Result of a database compaction attempt.
 *
 * @param success whether compaction was successful
 * @param message description of result or reason for failure
 */
record CompactionResult(boolean success, String message) {}
