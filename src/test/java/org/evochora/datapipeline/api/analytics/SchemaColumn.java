package org.evochora.datapipeline.api.analytics;

import java.util.List;

/**
 * A column of a plugin's schema as the tests of the plugins read it.
 *
 * @param name        Column name
 * @param type        Column data type
 * @param aggregation How the column carries into a row that stands for a tick range
 * @param description What a value of the column says
 */
public record SchemaColumn(String name, ColumnType type, Aggregation aggregation, String description) {

    /**
     * Reads the columns of a schema.
     *
     * @param schema The schema of the plugin
     * @return The columns in their order
     */
    public static List<SchemaColumn> of(TableSchema schema) {
        return schema.getColumns().stream()
            .map(column -> new SchemaColumn(column.name(), column.type(), column.aggregation(),
                column.description())).toList();
    }
}
