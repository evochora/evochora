package org.evochora.compiler.api;

import java.util.List;

/**
 * An exception that is thrown when one or more errors occur during the compilation process.
 * <p>
 * It is part of the public API and hides the internal exception types of the compiler.
 * <p>
 * Beside its message, it offers the errors one by one, through {@link #getErrors()}: each the place
 * and the message of one error as the diagnostics give them, without a level marker, so that a
 * caller can report each error on a line of its own. A compilation that fails on its diagnostics
 * hands over every error it found; thrown anywhere else, the list holds the one message.
 */
public class CompilationException extends Exception {

    private static final long serialVersionUID = 1L;

    /** The errors one by one; unmodifiable. */
    private final List<String> errors;

    /**
     * Constructs a new compilation exception with the specified detail message.
     * @param message The detail message.
     */
    public CompilationException(String message) {
        super(message, null);
        this.errors = List.of(String.valueOf(message));
    }

    /**
     * Constructs a new compilation exception with the specified detail message and cause.
     * @param message The detail message.
     * @param cause The cause.
     */
    public CompilationException(String message, Throwable cause) {
        super(message, cause);
        this.errors = List.of(String.valueOf(message));
    }

    /**
     * Constructs a new compilation exception with the specified detail message and source information.
     * @param message The detail message.
     * @param sourceInfo The source information.
     */
    public CompilationException(String message, SourceInfo sourceInfo) {
        super(String.format("%s at %s", message, sourceInfo), null);
        this.errors = List.of(getMessage());
    }

    /**
     * Constructs a new compilation exception for the errors a compilation found.
     *
     * @param message The detail message, the summary of the diagnostics.
     * @param errors The errors one by one, each the place and the message of one error without a
     *               level marker; must not be null and holds at least one error.
     */
    public CompilationException(String message, List<String> errors) {
        super(message, null);
        this.errors = List.copyOf(errors);
    }

    /**
     * Returns the errors one by one: each the place and the message of one error as the diagnostics
     * give them, without a level marker; warnings are not among them. Thrown anywhere but on the
     * diagnostics of a compilation, the list holds the one message of the exception.
     *
     * @return the errors, in the order they were found; unmodifiable and never empty
     */
    public List<String> getErrors() {
        return errors;
    }
}
