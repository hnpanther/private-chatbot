-- Index existing and newly embedded passages without regenerating vectors.
CREATE INDEX IF NOT EXISTS vector_store_text_idx ON vector_store USING gin (
    to_tsvector('simple', translate(coalesce(content, '') || ' ' || coalesce(metadata->>'source', ''),
                    'كيى۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩‌_', 'کیی01234567890123456789  '))
);
