package org.evochora.datapipeline.api.analytics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a table of a run holds, in the words its plugin gave it: the description that travels with
 * the data.
 * <p>
 * The indexer describes one table per plugin to the analytics store, the node lists them for a
 * run and the store puts the same texts into every Parquet file it hands out. A reader therefore
 * learns what a column means from the run it reads, whichever build wrote it and whichever plugins
 * it ran with.
 *
 * @param id           The id of the table, the metric id of its plugin
 * @param description  What the table holds and what one row of it is
 * @param kind         What the rows of the table are, which decides how it can be read
 * @param tickInterval The ticks between two rows of the table
 * @param columns      The columns, in the order they stand in a row
 */
public record TableDescription(String id, String description, TableKind kind, int tickInterval,
                               List<Column> columns) {

    /** Key of the table's description among the key-value metadata of a Parquet file. */
    public static final String TABLE_KEY = "description";

    /** Prefix of a column's key among the key-value metadata of a Parquet file; the column's name follows. */
    public static final String COLUMN_KEY_PREFIX = "description.";

    /**
     * One column of a table.
     *
     * @param name        Column name
     * @param type        The name of the logical type of its values, as
     *                    {@link ColumnType#getTypeName()} gives it
     * @param summed      Whether a row that stands for a tick range adds up the rows of the range;
     *                    a column that is not summed keeps the value of the range's first row
     * @param description What a value of the column says, with its unit where it has one
     */
    public record Column(String name, String type, boolean summed, String description) {
    }

    /**
     * Describes the table a plugin writes.
     *
     * @param plugin A plugin that knows its sampling, which it does once it has been initialized
     *               with an analytics context
     * @return The description of its table
     * @throws IllegalStateException if the plugin returns no schema
     */
    public static TableDescription of(IAnalyticsPlugin plugin) {
        TableSchema schema = AnalyticsPluginDefinition.schemaOf(plugin);
        List<Column> columns = new ArrayList<>(schema.getColumnCount());
        for (TableSchema.Column column : schema.getColumns()) {
            columns.add(new Column(column.name(), column.type().getTypeName(),
                column.aggregation() == Aggregation.SUM, column.description()));
        }
        return new TableDescription(plugin.getMetricId(), schema.getDescription(), schema.getKind(),
            plugin.getTickInterval(), columns);
    }

    /**
     * The descriptions as the key-value metadata of a Parquet file: the table's under
     * {@link #TABLE_KEY}, each column's under {@link #COLUMN_KEY_PREFIX} followed by its name.
     *
     * @return The keys and their texts, the table first and the columns in their order
     */
    public Map<String, String> asKeyValueMetadata() {
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put(TABLE_KEY, description);
        for (Column column : columns) {
            metadata.put(COLUMN_KEY_PREFIX + column.name(), column.description());
        }
        return metadata;
    }
}
