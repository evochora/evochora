package org.evochora.datapipeline.resources.analytics.wrappers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableDescription;
import org.evochora.datapipeline.api.analytics.TableKind;
import org.evochora.datapipeline.api.resources.IResource;
import org.evochora.datapipeline.api.resources.ResourceContext;
import org.evochora.datapipeline.api.resources.analytics.IAnalyticsDataWriter;
import org.evochora.datapipeline.api.resources.database.dto.TickRange;
import org.evochora.datapipeline.resources.AbstractResource;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

/**
 * Unit tests for {@link MonitoredAnalyticsDataWriter}: it forwards every call unchanged, counts
 * what one binding wrote and failed to write, and takes the length of its metric window from the
 * binding, the store or its default, in that order.
 */
@Tag("unit")
@ExtendWith(LogWatchExtension.class)
class MonitoredAnalyticsDataWriterTest {

    private static final String RUN = "run";

    /** The one setting of a store the wrapper reads. */
    private static final Config STORE_SETTINGS = ConfigFactory.parseMap(Map.of("metricsWindowSeconds", 30));

    /** A writer that remembers what it was handed and fails when told to. */
    private static final class RecordingWriter extends AbstractResource implements IAnalyticsDataWriter {
        final List<String> calls = new ArrayList<>();
        IOException failure;
        boolean failed;

        RecordingWriter() {
            super("analytics-store", ConfigFactory.empty());
        }

        @Override
        public void describeTable(String runId, TableDescription table, List<ManifestEntry> cards) throws IOException {
            calls.add("describe " + runId + " " + table.id() + " " + cards.size());
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public void replaceRows(String runId, String tableId, List<TickRange> tickRanges, List<Object[]> rows)
                throws IOException {
            calls.add("replace " + runId + " " + tableId + " " + tickRanges.size() + " " + rows.size());
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public UsageState getUsageState(String usageType) {
            return failed ? UsageState.FAILED : UsageState.ACTIVE;
        }

        @Override
        public boolean isHealthy() {
            return !failed;
        }
    }

    private static ResourceContext binding(Map<String, String> parameters) {
        return new ResourceContext("indexer", "analyticsOutput", "analytics-write", "analytics-store", parameters);
    }

    private static TableDescription table() {
        return new TableDescription("vitals", "A table.", TableKind.TIME_SERIES, 10,
            List.of(new TableDescription.Column("tick", "BIGINT", false, "The tick.")));
    }

    private static List<Object[]> rows(int count) {
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            rows.add(new Object[] {(long) i});
        }
        return rows;
    }

    @Test
    void everyCallReachesTheStoreAndIsCounted() throws Exception {
        RecordingWriter store = new RecordingWriter();
        MonitoredAnalyticsDataWriter wrapper = new MonitoredAnalyticsDataWriter(store, STORE_SETTINGS, binding(Map.of()));

        wrapper.describeTable(RUN, table(), List.of(new ManifestEntry()));
        wrapper.replaceRows(RUN, "vitals", List.of(new TickRange(0, 9), new TickRange(10, 19)), rows(3));
        wrapper.replaceRows(RUN, "vitals", List.of(new TickRange(20, 29)), rows(2));

        assertThat(store.calls).containsExactly("describe run vitals 1", "replace run vitals 2 3", "replace run vitals 1 2");
        assertThat(wrapper.getMetrics())
            .containsEntry("tables_described", 1L)
            .containsEntry("writes", 2L)
            .containsEntry("rows_written", 5L)
            .containsEntry("tick_ranges_replaced", 3L)
            .containsEntry("write_errors", 0L)
            .containsKeys("rows_per_sec", "write_latency_p50_ms", "write_latency_p99_ms");
    }

    @Test
    void aFailedCallIsCountedAndPassedOnAsItCame() {
        RecordingWriter store = new RecordingWriter();
        store.failure = new IOException("store cannot be written");
        MonitoredAnalyticsDataWriter wrapper = new MonitoredAnalyticsDataWriter(store, STORE_SETTINGS, binding(Map.of()));

        assertThatThrownBy(() -> wrapper.replaceRows(RUN, "vitals", List.of(new TickRange(0, 9)), rows(1)))
            .isSameAs(store.failure);
        assertThatThrownBy(() -> wrapper.describeTable(RUN, table(), List.of()))
            .isSameAs(store.failure);

        assertThat(wrapper.getMetrics())
            .containsEntry("write_errors", 2L)
            .containsEntry("writes", 0L)
            .containsEntry("rows_written", 0L)
            .containsEntry("tables_described", 0L);
    }

    @Test
    void theWrapperIsNamedAfterTheStoreAndTheUse() {
        MonitoredAnalyticsDataWriter wrapper = new MonitoredAnalyticsDataWriter(new RecordingWriter(),
            STORE_SETTINGS, binding(Map.of()));

        assertThat(wrapper.getResourceName()).isEqualTo("analytics-store-analytics-write");
        assertThat(wrapper.getContext().serviceName()).isEqualTo("indexer");
    }

    @Test
    void theStateAndTheHealthAreThoseOfTheStore() {
        RecordingWriter store = new RecordingWriter();
        MonitoredAnalyticsDataWriter wrapper = new MonitoredAnalyticsDataWriter(store, STORE_SETTINGS, binding(Map.of()));
        assertThat(wrapper.getUsageState("analytics-write")).isEqualTo(IResource.UsageState.ACTIVE);
        assertThat(wrapper.isHealthy()).isTrue();

        store.failed = true;

        assertThat(wrapper.getUsageState("analytics-write")).isEqualTo(IResource.UsageState.FAILED);
        assertThat(wrapper.isHealthy()).isFalse();
    }

    @Test
    void theWindowOfTheBindingComesBeforeThatOfTheStore() {
        Config storeWithBadWindow = ConfigFactory.parseMap(Map.of("metricsWindowSeconds", 0));

        assertThatCode(() -> new MonitoredAnalyticsDataWriter(new RecordingWriter(), storeWithBadWindow,
            binding(Map.of("metricsWindowSeconds", "5")))).doesNotThrowAnyException();
        assertThatThrownBy(() -> new MonitoredAnalyticsDataWriter(new RecordingWriter(), storeWithBadWindow,
            binding(Map.of())))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("metricsWindowSeconds");
    }

    @Test
    void aWindowGivenByNeitherTheBindingNorTheStoreIsRefused() {
        assertThatThrownBy(() -> new MonitoredAnalyticsDataWriter(new RecordingWriter(), ConfigFactory.empty(),
            binding(Map.of())))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("metricsWindowSeconds");
    }

    @Test
    void aWindowThatIsNoWholeNumberIsRefused() {
        assertThatThrownBy(() -> new MonitoredAnalyticsDataWriter(new RecordingWriter(), ConfigFactory.empty(),
            binding(Map.of("metricsWindowSeconds", "soon"))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("soon");
    }
}
