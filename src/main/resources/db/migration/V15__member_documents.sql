-- Single documents that a limited member may read besides the documents of the permitted categories.
CREATE TABLE chatbot_member_documents (
    member_id bigint NOT NULL,
    document_id bigint NOT NULL,
    PRIMARY KEY (member_id, document_id),
    CONSTRAINT chatbot_member_documents_member_fkey FOREIGN KEY (member_id) REFERENCES chatbot_members(id) ON DELETE CASCADE,
    -- The member stays limited when the document is deleted, so this never opens other documents.
    CONSTRAINT chatbot_member_documents_document_fkey FOREIGN KEY (document_id) REFERENCES knowledge_documents(id) ON DELETE CASCADE
);
CREATE INDEX idx_chatbot_member_documents_document ON chatbot_member_documents (document_id);
