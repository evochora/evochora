package org.evochora.datapipeline.api.analytics;

/**
 * The types a column of an analytics table can have.
 * <p>
 * A type is logical: it names the Java class a plugin delivers its values in, and an analytics
 * store maps it to a type of its own.
 */
public enum ColumnType {
    /**
     * 64-bit signed integer. Use for tick numbers, counters, IDs.
     */
    BIGINT("BIGINT", Long.class),
    
    /**
     * 32-bit signed integer. Use for counts, small numbers.
     */
    INTEGER("INTEGER", Integer.class),
    
    /**
     * 64-bit floating point. Use for averages, ratios, percentages.
     */
    DOUBLE("DOUBLE", Double.class),
    
    /**
     * Variable-length string. Use for labels, categories.
     */
    VARCHAR("VARCHAR", String.class),
    
    /**
     * Boolean (true/false).
     */
    BOOLEAN("BOOLEAN", Boolean.class);
    
    private final String typeName;
    private final Class<?> javaType;
    
    ColumnType(String typeName, Class<?> javaType) {
        this.typeName = typeName;
        this.javaType = javaType;
    }

    /**
     * Returns the class a value of this type has wherever rows are handed on as objects: from a
     * plugin to the indexer, and from the indexer to the store that keeps them.
     * <p>
     * A value is an instance of exactly this class or null. Nothing converts on the way, so a
     * column declared {@link #BIGINT} takes a {@code Long} and no {@code Integer}. How a store
     * keeps a value of the type is its own business.
     *
     * @return {@code Long} for {@link #BIGINT}, {@code Integer} for {@link #INTEGER},
     *         {@code Double} for {@link #DOUBLE}, {@code String} for {@link #VARCHAR} and
     *         {@code Boolean} for {@link #BOOLEAN}
     */
    public Class<?> getJavaType() {
        return javaType;
    }

    /**
     * Finds the type a column of a {@link TableDescription} names.
     *
     * @param name The name as {@link #getTypeName()} returns it
     * @return The type, or empty if no type has that name
     */
    public static java.util.Optional<ColumnType> named(String name) {
        for (ColumnType type : values()) {
            if (type.typeName.equals(name)) {
                return java.util.Optional.of(type);
            }
        }
        return java.util.Optional.empty();
    }
    
    /**
     * Returns the name of the logical type, which a store maps to its own type.
     *
     * @return The name, such as {@code "BIGINT"} or {@code "DOUBLE"}
     */
    public String getTypeName() {
        return typeName;
    }

    /**
     * Whether values of this type are whole numbers that can be added without losing anything.
     *
     * @return {@code true} for {@link #BIGINT} and {@link #INTEGER}, {@code false} otherwise
     */
    public boolean isIntegral() {
        return this == BIGINT || this == INTEGER;
    }
}

