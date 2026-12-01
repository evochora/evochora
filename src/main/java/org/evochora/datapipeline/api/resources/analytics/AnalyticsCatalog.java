package org.evochora.datapipeline.api.resources.analytics;

import java.util.List;

import org.evochora.datapipeline.api.analytics.ManifestEntry;
import org.evochora.datapipeline.api.analytics.TableDescription;

/**
 * What an analytics store holds for one run: its tables and the cards that draw them, each in the
 * words it was described with.
 * <p>
 * A card is not a table: several cards can read one table, and a table needs no card.
 *
 * @param tables The tables of the run, ordered by their id
 * @param cards  The cards of the run, ordered by their id
 */
public record AnalyticsCatalog(List<TableDescription> tables, List<ManifestEntry> cards) {

    /**
     * Creates the catalog from copies of the two lists.
     *
     * @param tables The tables of the run
     * @param cards  The cards of the run
     * @throws NullPointerException if a list or one of its elements is null
     */
    public AnalyticsCatalog {
        tables = List.copyOf(tables);
        cards = List.copyOf(cards);
    }
}
