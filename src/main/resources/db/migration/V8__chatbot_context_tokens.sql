-- Context window of the chatbot's own model in tokens. NULL uses the global setting.
ALTER TABLE chatbots ADD COLUMN llm_context_tokens integer;
