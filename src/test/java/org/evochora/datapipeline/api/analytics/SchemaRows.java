package org.evochora.datapipeline.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

/**
 * Holds the rows a plugin returns against its schema, for the tests of the plugins.
 * <p>
 * The analytics store refuses a row whose value has another class than its column's type; a
 * plugin's test applies the same rule to the rows it produces, so that such a row fails the build
 * of the plugin instead of a write of the store.
 */
public final class SchemaRows {

    private SchemaRows() {
        // Utility class
    }

    /**
     * Asserts that every row has one value per column of the schema, that every value is
     * {@code null} or has exactly the class {@link ColumnType#getJavaType()} names for its
     * column, and that the first value, the tick, is present.
     *
     * @param schema The schema of the plugin
     * @param rows   The rows the plugin returned
     */
    public static void assertRowsMatch(ParquetSchema schema, List<Object[]> rows) {
        List<ParquetSchema.Column> columns = schema.getColumns();
        for (int r = 0; r < rows.size(); r++) {
            Object[] row = rows.get(r);
            assertThat(row).as("row %d", r).isNotNull().hasSize(columns.size());
            assertThat(row[0]).as("tick of row %d", r).isNotNull();
            for (int c = 0; c < row.length; c++) {
                if (row[c] != null) {
                    assertThat(row[c].getClass())
                        .as("row %d, column '%s' of type %s", r, columns.get(c).name(), columns.get(c).type())
                        .isEqualTo(columns.get(c).type().getJavaType());
                }
            }
        }
    }
}
