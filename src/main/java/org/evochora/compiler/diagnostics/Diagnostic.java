package org.evochora.compiler.diagnostics;

/**
 * Represents a single diagnostic message (error, warning, info)
 * that occurs during the compilation process.
 *
 * @param type The type of the diagnostic (e.g., ERROR, WARNING).
 * @param message The diagnostic message.
 * @param fileName The name of the file where the issue occurred; empty for an issue in the configuration,
 *                 which has no file or line.
 * @param lineNumber The line number of the issue.
 */
public record Diagnostic(
        Type type,
        String message,
        String fileName,
        int lineNumber
) {
    /**
     * The type of a diagnostic message.
     */
    public enum Type {
        /** An error that prevents compilation. */
        ERROR,
        /** A warning that does not prevent compilation. */
        WARNING,
        /** An informational message. */
        INFO
    }

    /**
     * Returns the place and the message of the diagnostic, without its type: the file and the line
     * before the message, or the message alone for an issue that has no file.
     *
     * @return the place and the message
     */
    public String placeAndMessage() {
        if (fileName == null || fileName.isEmpty()) {
            return message;
        }
        return String.format("%s:%d: %s", fileName, lineNumber, message);
    }

    @Override
    public String toString() {
        return String.format("[%s] %s", type, placeAndMessage());
    }
}
