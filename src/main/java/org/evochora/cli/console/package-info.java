/**
 * What the command line interface knows about the console it writes to, and how it fits its
 * output to it.
 * <p>
 * Nothing here guesses. Whether a stream ends in a terminal, which characters that terminal can
 * represent and whether it interprets color codes is asked of the Java runtime and, on Windows, of
 * the console itself. Where an answer is missing, the output is the plain one: without color, and
 * with the plain form of every special character.
 */
package org.evochora.cli.console;
