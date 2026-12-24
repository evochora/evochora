package org.evochora.datapipeline.utils.compression;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;
import org.evochora.util.ConfigReader;
import org.evochora.util.InvalidConfigurationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
@DisplayName("CompressionCodecFactory Unit Tests")
class CompressionCodecFactoryTest {

    @Nested
    @DisplayName("Reading the compression block")
    class ReadingTheBlock {

        private static final String OWNER = "Storage 'any'";

        private static ICompressionCodec read(String settings) {
            return CompressionCodecFactory.read(ConfigReader.namedWithoutKeyCheck(OWNER, ConfigFactory.parseString(settings)), "compression");
        }

        @Test
        void aBlockThatIsSwitchedOffNeedsNeitherCodecNorLevel() {
            ICompressionCodec codec = read("compression { enabled = false }");

            assertThat(codec).isInstanceOf(NoneCodec.class);
            assertThat(codec.getName()).isEqualTo("none");
            assertThat(codec.getFileExtension()).isEmpty();
            assertThat(codec.getLevel()).isEqualTo(0);
        }

        @Test
        void zstdIsCreatedWithTheConfiguredLevel() {
            ICompressionCodec codec = read("compression { enabled = true, codec = zstd, level = 5 }");

            assertThat(codec).isInstanceOf(ZstdCodec.class);
            assertThat(codec.getName()).isEqualTo("zstd");
            assertThat(codec.getFileExtension()).isEqualTo(".zst");
            assertThat(codec.getLevel()).isEqualTo(5);
        }

        @Test
        void theCodecNoneCompressesNothing() {
            assertThat(read("compression { enabled = true, codec = none, level = 3 }")).isInstanceOf(NoneCodec.class);
        }

        @Test
        void theNameOfTheCodecIsTakenInAnyCase() {
            ICompressionCodec codec = read("compression { enabled = true, codec = ZSTD, level = 3 }");

            assertThat(codec).isInstanceOf(ZstdCodec.class);
            assertThat(codec.getName()).isEqualTo("zstd");
        }

        @ParameterizedTest
        @ValueSource(strings = {"compression", "compression.enabled", "compression.codec", "compression.level"})
        void aMissingSettingIsNamed(String setting) {
            Config complete = ConfigFactory.parseString("compression { enabled = true, codec = zstd, level = 3 }");

            assertThatThrownBy(() -> CompressionCodecFactory.read(
                    ConfigReader.namedWithoutKeyCheck(OWNER, complete.withoutPath(setting)), "compression"))
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessage(OWNER + ": setting '" + setting + "' is missing");
        }

        @Test
        void anUnknownSettingIsNamed() {
            assertThatThrownBy(() -> read("compression { enabled = false, algorithm = zstd }"))
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessageStartingWith(OWNER + ": unknown setting 'compression.algorithm'. Known settings: ");
        }

        @Test
        void anUnknownCodecIsRejected() {
            assertThatThrownBy(() -> read("compression { enabled = true, codec = invalid-codec, level = 3 }"))
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessage(OWNER + ": setting 'compression.codec' must be 'zstd' or 'none', but was 'invalid-codec'");
        }

        @Test
        void aLevelOutsideTheRangeOfTheCodecIsRejected() {
            assertThatThrownBy(() -> read("compression { enabled = true, codec = zstd, level = 99 }"))
                .isInstanceOf(InvalidConfigurationException.class)
                .hasMessage(OWNER + ": setting 'compression.level' must be at most 22, but was 99");
        }
    }

    @Nested
    @DisplayName("Magic Byte Detection Tests")
    class MagicByteDetection {

        @Test
        @DisplayName("ZSTD magic bytes are detected correctly")
        void zstdMagicBytes_returnsZstdCodec() {
            // Arrange: Data starting with ZSTD magic bytes
            byte[] zstdData = new byte[]{
                0x28, (byte)0xB5, 0x2F, (byte)0xFD,  // ZSTD magic
                0x01, 0x02, 0x03  // Dummy compressed data
            };

            // Act
            ICompressionCodec codec = CompressionCodecFactory.detectFromMagicBytes(zstdData);

            // Assert
            assertThat(codec).isInstanceOf(ZstdCodec.class);
            assertThat(codec.getName()).isEqualTo("zstd");
        }

        @Test
        @DisplayName("Uncompressed data returns NoneCodec")
        void noMagicBytes_returnsNoneCodec() {
            // Arrange: Random data without magic bytes
            byte[] uncompressedData = new byte[]{
                0x00, 0x01, 0x02, 0x03, 0x04
            };

            // Act
            ICompressionCodec codec = CompressionCodecFactory.detectFromMagicBytes(uncompressedData);

            // Assert
            assertThat(codec).isInstanceOf(NoneCodec.class);
        }

        @Test
        @DisplayName("Null data returns NoneCodec")
        void nullData_returnsNoneCodec() {
            // Act
            ICompressionCodec codec = CompressionCodecFactory.detectFromMagicBytes(null);

            // Assert
            assertThat(codec).isInstanceOf(NoneCodec.class);
        }

        @Test
        @DisplayName("Data shorter than 4 bytes returns NoneCodec")
        void shortData_returnsNoneCodec() {
            // Arrange: Data with only 3 bytes (not enough for ZSTD magic)
            byte[] shortData = new byte[]{0x28, (byte)0xB5, 0x2F};

            // Act
            ICompressionCodec codec = CompressionCodecFactory.detectFromMagicBytes(shortData);

            // Assert
            assertThat(codec).isInstanceOf(NoneCodec.class);
        }

        @Test
        @DisplayName("Partial ZSTD magic bytes return NoneCodec")
        void partialMagicBytes_returnsNoneCodec() {
            // Arrange: Data starting with partial ZSTD magic (only first 2 bytes match)
            byte[] partialMagic = new byte[]{
                0x28, (byte)0xB5, 0x00, 0x00  // First 2 match, last 2 don't
            };

            // Act
            ICompressionCodec codec = CompressionCodecFactory.detectFromMagicBytes(partialMagic);

            // Assert
            assertThat(codec).isInstanceOf(NoneCodec.class);
        }
    }
}
