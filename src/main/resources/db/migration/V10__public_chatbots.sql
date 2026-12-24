-- Public Unauthenticated Chatbots (Isolated & Hardened)
-- Adds opt-in public access configuration to chatbots and durable daily usage metering in public_chat_usage.

ALTER TABLE chatbots ADD COLUMN IF NOT EXISTS public_access BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE chatbots ADD COLUMN IF NOT EXISTS public_slug VARCHAR(80);
ALTER TABLE chatbots ADD COLUMN IF NOT EXISTS public_show_sources BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE chatbots ADD COLUMN IF NOT EXISTS public_session_token_limit BIGINT;
ALTER TABLE chatbots ADD COLUMN IF NOT EXISTS public_daily_token_limit BIGINT;
ALTER TABLE chatbots ADD COLUMN IF NOT EXISTS public_max_message_chars INTEGER;

CREATE UNIQUE INDEX IF NOT EXISTS uq_chatbots_public_slug ON chatbots (public_slug);

CREATE TABLE IF NOT EXISTS public_chat_usage (
    usage_date    DATE   NOT NULL,
    chatbot_id    BIGINT NOT NULL REFERENCES chatbots (id) ON DELETE CASCADE,
    request_count BIGINT NOT NULL DEFAULT 0,
    total_tokens  BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (usage_date, chatbot_id)
);

CREATE INDEX IF NOT EXISTS idx_public_chat_usage_date ON public_chat_usage (usage_date);
