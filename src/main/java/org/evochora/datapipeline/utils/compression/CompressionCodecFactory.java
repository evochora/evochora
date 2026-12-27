package org.evochora.datapipeline.utils.compression;

import java.util.Locale;
import java.util.OptionalInt;

import org.evochora.util.ConfigReader;

/**
 * Factory for creating compression codecs: from the {@code compression} block of a
 * configuration, and from the extension or the first bytes of a file.
 * <p>
 * {@link #read(ConfigReader, String)} reads the block:
 * <pre>
 * compression {
 *   enabled = true
 *   codec = "zstd"
 *   level = 3
 * }
 * </pre>
 * {@code enabled} is required. Where it is true, {@code codec} and {@code level} are required as well;
 * where it is false, nothing is compressed and the two are not read.
 * <p>
 * <strong>Thread Safety:</strong> This factory is stateless and thread-safe.
 * Returned codec instances are also thread-safe for concurrent stream creation.
 *
 * @see ICompressionCodec
 * @see NoneCodec
 * @see ZstdCodec
 */
public class CompressionCodecFactory {

    /**
     * The settings of the compression, read from the block that sets it.
     * <p>
     * <strong>Thread Safety:</strong> immutable.
     */
    private static final class Settings {

        private static final ConfigReader.Keys KEYS = new ConfigReader.Keys();
        private static final String ENABLED = KEYS.add("enabled");
        private static final String CODEC = KEYS.add("codec");
        private static final String LEVEL = KEYS.add("level");

        /**
         * The level zstd compresses with; empty where nothing is compressed, because {@code enabled} is
         * false or the codec is {@code none}.
         */
        private final OptionalInt zstdLevel;

        /**
         * Reads the settings; {@code codec} and {@code level} only where {@code enabled} is true.
         *
         * @param reader the reader of the block
         * @throws org.evochora.util.InvalidConfigurationException if {@code enabled} is missing, if {@code codec} or
         *                                       {@code level} is missing where {@code enabled} is true,
         *                                       if a setting is of the wrong type, or if the codec or
         *                                       its level is not one a codec has; the message names the
         *                                       setting
         */
        private Settings(ConfigReader reader) {
            zstdLevel = reader.requiredBoolean(ENABLED) ? readZstdLevel(reader) : OptionalInt.empty();
        }

        private static OptionalInt readZstdLevel(ConfigReader reader) {
            String codecName = reader.requiredString(CODEC);
            return switch (codecName.toLowerCase(Locale.ROOT)) {
                case "zstd" -> OptionalInt.of(reader.requiredInt(LEVEL, ZstdCodec.MIN_LEVEL, ZstdCodec.MAX_LEVEL));
                case "none" -> {
                    reader.requiredInt(LEVEL);
                    yield OptionalInt.empty();
                }
                default -> throw reader.invalid(CODEC, "must be 'zstd' or 'none', but was '" + codecName + "'");
            };
        }
    }

    /**
     * Reads the block that sets how a component compresses what it writes, and creates its codec.
     *
     * @param reader the reader of the settings that hold the block
     * @param key the key of the block in those settings
     * @return the codec the block names, or a {@link NoneCodec} where {@code enabled} is false or the
     *         codec is {@code none}
     * @throws org.evochora.util.InvalidConfigurationException if the block or {@code enabled} is missing, if {@code
     *                                       codec} or {@code level} is missing where {@code enabled} is
     *                                       true, if the block holds a key it does not know or a
     *                                       setting of the wrong type, or if the codec or its level is
     *                                       not one a codec has; the message names the setting
     */
    public static ICompressionCodec read(ConfigReader reader, String key) {
        OptionalInt zstdLevel = new Settings(reader.block(key, Settings.KEYS)).zstdLevel;
        return zstdLevel.isPresent() ? new ZstdCodec(zstdLevel.getAsInt()) : new NoneCodec();
    }

    /**
     * Detects the appropriate codec from a file extension.
     * <p>
     * This method is used when reading files to auto-detect compression based on
     * the file extension, independent of the configured codec for writing.
     * <p>
     * Supported extensions:
     * <ul>
     *   <li>".zst" → {@link ZstdCodec} with default level</li>
     *   <li>No extension or unrecognized → {@link NoneCodec}</li>
     * </ul>
     *
     * @param filename the filename or path to detect codec from
     * @return the appropriate codec for the file extension (never null)
     */
    public static ICompressionCodec detectFromExtension(String filename) {
        if (filename == null || filename.isEmpty()) {
            return new NoneCodec();
        }

        // Check known compression extensions
        if (filename.endsWith(".zst")) {
            return new ZstdCodec(3);  // Default compression level for reading
        }

        // No recognized compression extension
        return new NoneCodec();
    }

    /**
     * Auto-detects codec from magic bytes in compressed data.
     * <p>
     * This method is used when reading database BLOBs or other binary data
     * where no filename extension is available. It inspects the first bytes
     * of the data to identify the compression format.
     * <p>
     * Supported formats:
     * <ul>
     *   <li>ZSTD: Magic bytes {@code 0x28 0xB5 0x2F 0xFD} → {@link ZstdCodec}</li>
     *   <li>No magic bytes or unrecognized → {@link NoneCodec} (uncompressed)</li>
     * </ul>
     * <p>
     * <strong>Note:</strong> Compression level is irrelevant for decompression.
     * ZSTD automatically detects the compression parameters from the frame header.
     *
     * @param data the compressed data (must be at least 4 bytes for ZSTD detection)
     * @return the appropriate codec for the data format (never null)
     */
    public static ICompressionCodec detectFromMagicBytes(byte[] data) {
        if (data == null || data.length < 4) {
            return new NoneCodec();  // Not enough data for magic byte check
        }

        // Check for ZSTD magic bytes: 0x28 0xB5 0x2F 0xFD
        // These 4 bytes uniquely identify ZSTD-compressed data
        if (data[0] == 0x28 && 
            data[1] == (byte)0xB5 && 
            data[2] == 0x2F && 
            data[3] == (byte)0xFD) {
            return new ZstdCodec();  // Default level (irrelevant for reading)
        }

        // No recognized magic bytes - assume uncompressed
        return new NoneCodec();
    }

    /**
     * Private constructor to prevent instantiation of utility class.
     */
    private CompressionCodecFactory() {
        throw new UnsupportedOperationException("Utility class cannot be instantiated");
    }
}
