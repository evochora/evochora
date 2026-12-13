package org.evochora.datapipeline.utils.compression;

import com.typesafe.config.Config;
import java.util.Locale;

/**
 * Factory for creating compression codecs from Typesafe Config.
 * <p>
 * Supports three configuration scenarios for backward compatibility and explicit control:
 * <ol>
 *   <li><strong>No compression section:</strong> Returns {@link NoneCodec} (backward compatible)</li>
 *   <li><strong>Explicit disabled:</strong> {@code compression.enabled = false} → {@link NoneCodec}</li>
 *   <li><strong>Enabled with codec:</strong> {@code compression.enabled = true, codec = "zstd"} → {@link ZstdCodec}</li>
 * </ol>
 * <p>
 * <strong>Configuration Examples:</strong>
 * <pre>
 * # Scenario 1: No compression (backward compatible with existing configs)
 * # compression section missing entirely
 * storage {
 *   className = "org.evochora.datapipeline.resources.storage.FileSystemStorageResource"
 *   options {
 *     rootDirectory = "/data"
 *   }
 * }
 *
 * # Scenario 2: Explicitly disabled compression
 * storage {
 *   className = "org.evochora.datapipeline.resources.storage.FileSystemStorageResource"
 *   options {
 *     rootDirectory = "/data"
 *     compression {
 *       enabled = false
 *     }
 *   }
 * }
 *
 * # Scenario 3: Enabled with zstd codec (recommended for production)
 * storage {
 *   className = "org.evochora.datapipeline.resources.storage.FileSystemStorageResource"
 *   options {
 *     rootDirectory = "/data"
 *     compression {
 *       enabled = true
 *       codec = "zstd"
 *       level = 3  # Optional, default: 3
 *     }
 *   }
 * }
 * </pre>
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
     * Creates a compression codec from configuration.
     * <p>
     * Configuration resolution logic:
     * <ol>
     *   <li>If {@code compression} section is missing → {@link NoneCodec}</li>
     *   <li>If {@code compression.enabled} is false or missing → {@link NoneCodec}</li>
     *   <li>If {@code compression.enabled} is true → create codec specified by {@code compression.codec}</li>
     * </ol>
     * <p>
     * When compression is enabled, the {@code codec} parameter is required and must be one of:
     * <ul>
     *   <li>"zstd" → {@link ZstdCodec} (recommended)</li>
     *   <li>"none" → {@link NoneCodec} (explicit no-op)</li>
     * </ul>
     *
     * @param config the configuration object (typically a resource's options config)
     * @return a compression codec instance (never null due to Null Object Pattern)
     * @throws IllegalArgumentException if compression is enabled but codec is invalid or missing
     */
    public static ICompressionCodec create(Config config) {
        // Scenario 1: No compression section → backward compatible default (NoneCodec)
        if (!config.hasPath("compression")) {
            return new NoneCodec();
        }

        Config compressionConfig = config.getConfig("compression");

        // Scenario 2: Explicitly disabled (compression.enabled = false or missing)
        // Note: If 'enabled' key is missing, we treat it as disabled (conservative default)
        boolean enabled = compressionConfig.hasPath("enabled")
            ? compressionConfig.getBoolean("enabled")
            : false;

        if (!enabled) {
            return new NoneCodec();
        }

        // Scenario 3: Compression is enabled - codec parameter is required
        if (!compressionConfig.hasPath("codec")) {
            throw new IllegalArgumentException(
                "Compression is enabled but 'codec' parameter is missing. " +
                "Specify a codec: compression { enabled = true, codec = \"zstd\" }"
            );
        }

        String codecName = compressionConfig.getString("codec");
        return compressionConfig.hasPath("level")
            ? create(codecName, compressionConfig.getInt("level"))
            : create(codecName);
    }

    /**
     * Creates the codec of the given name, with the codec's own default level.
     *
     * @param codecName the codec's name: "zstd" or "none", in any case
     * @return the codec
     * @throws IllegalArgumentException if the name is not a codec's
     */
    public static ICompressionCodec create(String codecName) {
        return byName(codecName, null);
    }

    /**
     * Creates the codec of the given name with the given compression level.
     *
     * @param codecName the codec's name: "zstd" or "none", in any case
     * @param level the compression level, for a codec that has one
     * @return the codec
     * @throws IllegalArgumentException if the name is not a codec's, or the level is outside the
     *                                  codec's range
     */
    public static ICompressionCodec create(String codecName, int level) {
        return byName(codecName, level);
    }

    private static ICompressionCodec byName(String codecName, Integer level) {
        return switch (codecName.toLowerCase(Locale.ROOT)) {
            case "zstd" -> level == null ? new ZstdCodec() : new ZstdCodec(level);
            case "none" -> new NoneCodec();
            default -> throw new IllegalArgumentException(
                "Unknown compression codec: '" + codecName + "'. Supported codecs: 'zstd', 'none'");
        };
    }

    /**
     * Convenience method to create codec and validate environment in one step.
     * <p>
     * Equivalent to:
     * <pre>
     * ICompressionCodec codec = create(config);
     * codec.validateEnvironment();
     * return codec;
     * </pre>
     * <p>
     * Use this method at resource initialization to fail-fast if compression
     * environment is invalid (e.g., missing native libraries).
     *
     * @param config the configuration object
     * @return a validated compression codec instance
     * @throws IllegalArgumentException if codec configuration is invalid
     * @throws CompressionException if codec environment validation fails
     */
    public static ICompressionCodec createAndValidate(Config config) throws CompressionException {
        ICompressionCodec codec = create(config);
        codec.validateEnvironment();
        return codec;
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
