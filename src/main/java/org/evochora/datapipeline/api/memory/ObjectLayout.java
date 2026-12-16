package org.evochora.datapipeline.api.memory;

import java.lang.management.ManagementFactory;
import java.util.Optional;

import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.management.VMOption;

/**
 * The object layout of a JVM and the heap sizes of the pieces a recorded organism is built from
 * under it.
 * <p>
 * A JVM either stores object references compressed, in four bytes, or in full, in eight; it
 * compresses them by default while the heap stays below {@link #COMPRESSED_REFERENCES_HEAP_LIMIT}.
 * The sizes differ between the two layouts, so the memory estimate takes the set of the JVM it runs
 * in. The sizes were measured on the deserialized protobuf messages of a recorded organism
 * ({@code OrganismState}), with vectors of two components.
 * <p>
 * <strong>Thread Safety:</strong> immutable; {@link #reportedByRunningJvm()} may be called from
 * any thread.
 */
public enum ObjectLayout {

    /** References in four bytes, the layout of a heap below {@link #COMPRESSED_REFERENCES_HEAP_LIMIT}. */
    COMPRESSED_REFERENCES(4, 56, 128, 168, 304, 40, 1_400),

    /** References in eight bytes, the layout of a larger heap or of a JVM told not to compress. */
    UNCOMPRESSED_REFERENCES(8, 64, 136, 200, 336, 48, 1_567);

    /** The largest heap under which a JVM compresses its references by default. */
    public static final long COMPRESSED_REFERENCES_HEAP_LIMIT = 32L * 1024 * 1024 * 1024;

    private final int referenceBytes;
    private final int scalarRegisterValueBytes;
    private final int vectorBytes;
    private final int vectorRegisterValueBytes;
    private final int callFrameBytes;
    private final int persistentSnapshotBytes;
    private final int organismStateBytes;

    ObjectLayout(int referenceBytes, int scalarRegisterValueBytes, int vectorBytes, int vectorRegisterValueBytes,
                 int callFrameBytes, int persistentSnapshotBytes, int organismStateBytes) {
        this.referenceBytes = referenceBytes;
        this.scalarRegisterValueBytes = scalarRegisterValueBytes;
        this.vectorBytes = vectorBytes;
        this.vectorRegisterValueBytes = vectorRegisterValueBytes;
        this.callFrameBytes = callFrameBytes;
        this.persistentSnapshotBytes = persistentSnapshotBytes;
        this.organismStateBytes = organismStateBytes;
    }

    /**
     * Returns the bytes of one object reference.
     *
     * @return the bytes of a reference in this layout
     */
    public int referenceBytes() {
        return referenceBytes;
    }

    /**
     * Returns the heap size of a register value that holds a scalar.
     *
     * @return the bytes of a scalar {@code RegisterValue}
     */
    public int scalarRegisterValueBytes() {
        return scalarRegisterValueBytes;
    }

    /**
     * Returns the heap size of a vector, as a location stack entry holds it.
     *
     * @return the bytes of a {@code Vector}
     */
    public int vectorBytes() {
        return vectorBytes;
    }

    /**
     * Returns the heap size of a register value that holds a vector, the value and its vector
     * together.
     *
     * @return the bytes of a {@code RegisterValue} with its {@code Vector}
     */
    public int vectorRegisterValueBytes() {
        return vectorRegisterValueBytes;
    }

    /**
     * Returns the heap size of a call frame without the registers it saved.
     *
     * @return the bytes of a {@code ProcFrame} without its saved registers
     */
    public int callFrameBytes() {
        return callFrameBytes;
    }

    /**
     * Returns the heap size of the persistent-state snapshot of one procedure without its
     * registers.
     *
     * @return the bytes of a {@code ProcedureRegisterSnapshot} without its registers
     */
    public int persistentSnapshotBytes() {
        return persistentSnapshotBytes;
    }

    /**
     * Returns the heap size of a recorded organism without its registers, stacks and
     * persistent-state snapshots.
     *
     * @return the bytes of an {@code OrganismState} without its lists
     */
    public int organismStateBytes() {
        return organismStateBytes;
    }

    /**
     * Returns the layout of the running JVM, or the compressed one when the JVM does not say.
     * <p>
     * A JVM that does not say is taken to compress its references, as every JVM does by default
     * below {@link #COMPRESSED_REFERENCES_HEAP_LIMIT}; above that limit the estimate built on it
     * may be too low, which the caller reports.
     *
     * @return the layout the memory estimate prices recorded organisms with
     */
    public static ObjectLayout ofRunningJvm() {
        return reportedByRunningJvm().orElse(COMPRESSED_REFERENCES);
    }

    /**
     * Returns the layout the running JVM reports through its diagnostic interface.
     *
     * @return the reported layout, or empty if the JVM offers no diagnostic interface or does not
     *         know the option for compressed references
     */
    public static Optional<ObjectLayout> reportedByRunningJvm() {
        HotSpotDiagnosticMXBean diagnostics;
        try {
            diagnostics = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
        } catch (IllegalArgumentException notAPlatformInterface) {
            return Optional.empty();
        }
        if (diagnostics == null) {
            return Optional.empty();
        }
        VMOption option;
        try {
            option = diagnostics.getVMOption("UseCompressedOops");
        } catch (IllegalArgumentException unknownOption) {
            return Optional.empty();
        }
        return Optional.of(Boolean.parseBoolean(option.getValue()) ? COMPRESSED_REFERENCES : UNCOMPRESSED_REFERENCES);
    }
}
