package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.util.Locale;

/**
 * Stores the folded search text and the numbers of every passage. Folding Persian letters and digits takes about one
 * millisecond for each passage, so doing it inside the query made keyword search exceed its time limit when some
 * thousand passages matched. PostgreSQL keeps both columns up to date for every writer. H2 has no vector_store.
 */
public class V14__SearchColumns extends BaseJavaMigration {

    @Override
    public void migrate(Context context) throws Exception {
        String product = context.getConnection().getMetaData().getDatabaseProductName();
        if (!product.toLowerCase(Locale.ROOT).contains("postgres")) return;
        try (var st = context.getConnection().createStatement()) {
            // Weight A is the passage and D the file name, so a match in the text ranks first. A dot in a file name separates words.
            // Longer digit runs are no identifiers, and an index entry has a size limit.
            st.execute("""
                    ALTER TABLE vector_store
                        ADD COLUMN search_text tsvector GENERATED ALWAYS AS (
                            setweight(to_tsvector('simple', translate(coalesce(content, ''),
                                'كيى۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩‌_', 'کیی01234567890123456789  ')), 'A') ||
                            setweight(to_tsvector('simple', translate(coalesce(metadata->>'source', ''),
                                'كيى۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩‌_.', 'کیی01234567890123456789   ')), 'D')) STORED,
                        ADD COLUMN numbers text[] GENERATED ALWAYS AS (
                            string_to_array(btrim(regexp_replace(regexp_replace(
                                translate(coalesce(content, ''), '۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩', '01234567890123456789'),
                                '[0-9]{21,}', ' ', 'g'), '[^0-9]+', ' ', 'g')), ' ')) STORED
                    """);
            st.execute("DROP INDEX IF EXISTS vector_store_text_idx");
            st.execute("CREATE INDEX vector_store_text_idx ON vector_store USING gin (search_text)");
            st.execute("CREATE INDEX vector_store_numbers_idx ON vector_store USING gin (numbers)");
        }
    }
}
