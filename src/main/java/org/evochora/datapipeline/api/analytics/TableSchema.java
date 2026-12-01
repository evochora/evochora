package org.evochora.datapipeline.api.analytics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Defines the schema of the table an analytics plugin fills.
 * <p>
 * Plugins define their schema declaratively, and the indexer describes the table to the
 * analytics store from it.
 * <p>
 * <strong>Example:</strong>
 * <pre>{@code
 * ParquetSchema schema = ParquetSchema.builder("The living organisms and the births among them.")
 *     .column("tick", ColumnType.BIGINT, "Tick of the recording.")
 *     .column("alive_count", ColumnType.INTEGER, "Organisms alive at the tick.")
 *     .column("avg_energy", ColumnType.DOUBLE, "Mean energy of the living organisms.")
 *     .column("births", ColumnType.INTEGER, Aggregation.SUM, "Organisms born since the previous row.")
 *     .build();
 * }</pre>
 * <p>
 * <strong>Descriptions.</strong> The table and every column say in a sentence what they hold. The
 * descriptions travel with the data: the analytics store keeps them with the table, and whoever
 * reads a table reads them there instead of in this code. They are therefore written for
 * a reader who has the table and nothing else.
 * <p>
 * <strong>Aggregation.</strong> Every column says how it is carried into a row that stands for a
 * tick range: a {@link Aggregation#SAMPLE} column, the default, keeps the value of the range's
 * first row, a {@link Aggregation#SUM} column the values of every row of the range added up.
 * <p>
 * <strong>Kind.</strong> A table is a {@link TableKind#TIME_SERIES} unless the builder is told
 * that it is a list of {@link TableKind#EVENTS}, which may hold no {@code SUM} column.
 * <p>
 * <strong>Thread Safety:</strong> Immutable after construction.
 */
public final class ParquetSchema {
    
    private final String description;
    private final TableKind kind;
    private final List<Column> columns;
    
    private ParquetSchema(String description, TableKind kind, List<Column> columns) {
        this.description = description;
        this.kind = kind;
        this.columns = Collections.unmodifiableList(new ArrayList<>(columns));
    }

    /**
     * Says what the rows of the table are.
     *
     * @return The kind of the table
     */
    public TableKind getKind() {
        return kind;
    }

    /**
     * Says what the table holds and what one row of it is.
     *
     * @return Description of the table
     */
    public String getDescription() {
        return description;
    }
    
    /**
     * Returns the list of columns in this schema.
     *
     * @return Immutable list of columns
     */
    public List<Column> getColumns() {
        return columns;
    }
    
    /**
     * Returns the number of columns in this schema.
     *
     * @return Column count
     */
    public int getColumnCount() {
        return columns.size();
    }
    
    /**
     * Names the columns declared {@link Aggregation#SUM}, in column order.
     *
     * @return Names of the summed columns, empty if the schema has none
     */
    public java.util.List<String> summedColumnNames() {
        java.util.List<String> names = new java.util.ArrayList<>();
        for (Column column : columns) {
            if (column.aggregation() == Aggregation.SUM) {
                names.add(column.name());
            }
        }
        return names;
    }

    /**
     * Returns the positions of the columns declared {@link Aggregation#SUM}, in column order.
     * <p>
     * An empty result says that every column of this schema is sampled, which is the case that
     * needs no accumulation at all.
     *
     * @return Indexes of the summed columns, empty if the schema has none
     */
    public int[] summedColumnIndexes() {
        int count = 0;
        for (Column column : columns) {
            if (column.aggregation() == Aggregation.SUM) {
                count++;
            }
        }
        int[] indexes = new int[count];
        int next = 0;
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).aggregation() == Aggregation.SUM) {
                indexes[next++] = i;
            }
        }
        return indexes;
    }

    /**
     * Creates a new schema builder.
     *
     * @param description What the table holds and what one row of it is
     * @return New builder instance
     * @throws IllegalArgumentException if the description is null or empty
     */
    public static Builder builder(String description) {
        return new Builder(description);
    }
    
    /**
     * Represents a single column in the schema.
     *
     * @param name Column name (must be valid SQL identifier)
     * @param type Column data type
     * @param aggregation How the column carries into a row that stands for a tick range
     * @param description What a value of the column says, with its unit where it has one
     */
    public record Column(String name, ColumnType type, Aggregation aggregation, String description) {
        /**
         * Creates a new column definition.
         *
         * @param name Column name (must not be null or empty)
         * @param type Column type (must not be null)
         * @param aggregation Aggregation (must not be null)
         * @param description Description (must not be null or empty)
         * @throws IllegalArgumentException if name or description is null/empty, type or
         *         aggregation is null, or a summed column has a type whose values cannot be added
         */
        public Column {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Column name must not be null or empty");
            }
            if (type == null) {
                throw new IllegalArgumentException("Column type must not be null");
            }
            if (aggregation == null) {
                throw new IllegalArgumentException("Column aggregation must not be null");
            }
            if (description == null || description.isBlank()) {
                throw new IllegalArgumentException("Column '" + name + "' has no description");
            }
            // Summing a rate or an average produces a number nothing measures, and summing text
            // or a flag produces nothing at all, so only whole numbers may be declared summed
            if (aggregation == Aggregation.SUM && !type.isIntegral()) {
                throw new IllegalArgumentException("Column '" + name + "' is declared "
                    + Aggregation.SUM + " but has type " + type
                    + "; a summed column counts events and must be INTEGER or BIGINT");
            }
        }
    }
    
    /**
     * Builder for constructing ParquetSchema instances.
     */
    public static final class Builder {
        private final String description;
        private TableKind kind = TableKind.TIME_SERIES;
        private final List<Column> columns = new ArrayList<>();
        
        private Builder(String description) {
            if (description == null || description.isBlank()) {
                throw new IllegalArgumentException("Table description must not be null or empty");
            }
            this.description = description;
        }
        
        /**
         * Adds a sampled column to the schema, which keeps the value of the first row of a tick
         * range.
         *
         * @param name Column name
         * @param type Column type
         * @param description What a value of the column says, with its unit where it has one
         * @return This builder for chaining
         * @throws IllegalArgumentException if the description is null or empty
         */
        public Builder column(String name, ColumnType type, String description) {
            return column(name, type, Aggregation.SAMPLE, description);
        }

        /**
         * Adds a column to the schema, saying how it carries into a row that stands for a tick
         * range.
         *
         * @param name Column name
         * @param type Column type
         * @param aggregation {@link Aggregation#SAMPLE} for a state or a rate,
         *        {@link Aggregation#SUM} for a count of events
         * @param description What a value of the column says, with its unit where it has one
         * @return This builder for chaining
         * @throws IllegalArgumentException if the description is null or empty, or a summed
         *         column has a type whose values cannot be added
         */
        public Builder column(String name, ColumnType type, Aggregation aggregation, String description) {
            columns.add(new Column(name, type, aggregation, description));
            return this;
        }
        
        /**
         * Says what the rows of the table are. A table is a {@link TableKind#TIME_SERIES} unless
         * this is called.
         *
         * @param kind The kind of the table
         * @return This builder for chaining
         * @throws IllegalArgumentException if the kind is null
         */
        public Builder kind(TableKind kind) {
            if (kind == null) {
                throw new IllegalArgumentException("Table kind must not be null");
            }
            this.kind = kind;
            return this;
        }

        /**
         * Builds the schema.
         *
         * @return Immutable ParquetSchema
         * @throws IllegalStateException if no columns were added, or a list of events declares a
         *         summed column
         */
        public ParquetSchema build() {
            if (columns.isEmpty()) {
                throw new IllegalStateException("Schema must have at least one column");
            }
            if (kind == TableKind.EVENTS) {
                for (Column column : columns) {
                    // A sum over a range of ticks belongs to a row that stands for the range, and
                    // a list of events has no such row
                    if (column.aggregation() == Aggregation.SUM) {
                        throw new IllegalStateException("Column '" + column.name() + "' is declared "
                            + Aggregation.SUM + " in a table of kind " + TableKind.EVENTS
                            + "; only a " + TableKind.TIME_SERIES + " has rows a sum can stand in");
                    }
                }
            }
            return new ParquetSchema(description, kind, columns);
        }
    }
}

