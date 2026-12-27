-- Per-department document/category limits on chatbots and explicit chatbot access granting for role groups.

-- 1. Allow role-group rules on a chatbot to also grant access to the chatbot (default TRUE).
ALTER TABLE chatbot_role_limits ADD COLUMN grants_access boolean DEFAULT TRUE NOT NULL;

-- 2. Extend chatbot_departments with default all_documents = TRUE and optional category/document limits.
ALTER TABLE chatbot_departments ADD COLUMN all_documents boolean DEFAULT TRUE NOT NULL;
ALTER TABLE chatbot_departments ADD COLUMN granted_by varchar(150);
ALTER TABLE chatbot_departments ADD COLUMN created_at timestamp;

CREATE TABLE chatbot_department_categories (
    chatbot_id bigint NOT NULL,
    department_id bigint NOT NULL,
    category_id bigint NOT NULL,
    PRIMARY KEY (chatbot_id, department_id, category_id),
    CONSTRAINT chatbot_dept_cats_link_fkey FOREIGN KEY (chatbot_id, department_id)
        REFERENCES chatbot_departments(chatbot_id, department_id) ON DELETE CASCADE,
    CONSTRAINT chatbot_dept_cats_cat_fkey FOREIGN KEY (category_id) REFERENCES document_categories(id)
);
CREATE INDEX idx_chatbot_dept_cats_category ON chatbot_department_categories (category_id);

CREATE TABLE chatbot_department_documents (
    chatbot_id bigint NOT NULL,
    department_id bigint NOT NULL,
    document_id bigint NOT NULL,
    PRIMARY KEY (chatbot_id, department_id, document_id),
    CONSTRAINT chatbot_dept_docs_link_fkey FOREIGN KEY (chatbot_id, department_id)
        REFERENCES chatbot_departments(chatbot_id, department_id) ON DELETE CASCADE,
    CONSTRAINT chatbot_dept_docs_doc_fkey FOREIGN KEY (document_id) REFERENCES knowledge_documents(id) ON DELETE CASCADE
);
CREATE INDEX idx_chatbot_dept_docs_document ON chatbot_department_documents (document_id);
