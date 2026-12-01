package org.evochora.datapipeline.api.resources.analytics;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;

/**
 * Rows of an analytics table as one Parquet file, handed out by an {@link IAnalyticsDataReader}.
 * <p>
 * The caller reads {@link #content()} and closes this object, which closes the stream and releases
 * whatever the store holds for it.
 *
 * @param rowCount How many rows the file holds; zero for a file with the table's columns and no row
 * @param content  The bytes of the Parquet file, read once from beginning to end
 */
public record AnalyticsParquet(long rowCount, InputStream content) implements Closeable {

    /**
     * Creates the answer.
     *
     * @param rowCount How many rows the file holds
     * @param content  The bytes of the Parquet file
     * @throws IllegalArgumentException if the row count is negative or the content is null
     */
    public AnalyticsParquet {
        if (rowCount < 0) {
            throw new IllegalArgumentException("rowCount must not be negative, got " + rowCount);
        }
        if (content == null) {
            throw new IllegalArgumentException("content must not be null");
        }
    }

    /**
     * Closes the stream.
     *
     * @throws IOException if the stream cannot be closed
     */
    @Override
    public void close() throws IOException {
        content.close();
    }
}
