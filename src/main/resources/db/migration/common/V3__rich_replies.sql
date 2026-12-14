-- Existing assistants support rich replies. Historical messages retain the Markdown fallback.
ALTER TABLE chatbots ADD COLUMN charts_enabled BOOLEAN DEFAULT TRUE NOT NULL;
ALTER TABLE chatbots ADD COLUMN tables_enabled BOOLEAN DEFAULT TRUE NOT NULL;
ALTER TABLE chatbots ADD COLUMN diagrams_enabled BOOLEAN DEFAULT TRUE NOT NULL;
ALTER TABLE chat_messages ADD COLUMN rich_blocks ${richJsonType};
