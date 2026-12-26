-- 1. Chatbots that answer only from documents, with an optional message of their own when nothing is found.
ALTER TABLE chatbots ADD COLUMN documents_only boolean DEFAULT FALSE NOT NULL;
ALTER TABLE chatbots ADD COLUMN no_answer_message varchar(500);

-- An encrypted model key is longer than the key itself.
ALTER TABLE chatbots ALTER COLUMN llm_api_key SET DATA TYPE varchar(2000);

-- 2. Validity of controlled documents. A locked value was chosen by a person and is never changed automatically.
ALTER TABLE knowledge_documents ADD COLUMN validity varchar(16) DEFAULT 'VALID' NOT NULL;
ALTER TABLE knowledge_documents ADD COLUMN validity_locked boolean DEFAULT FALSE NOT NULL;
ALTER TABLE knowledge_documents ADD CONSTRAINT knowledge_documents_validity_check
    CHECK (validity IN ('VALID', 'SUPERSEDED', 'DRAFT'));

-- 3. Document types of a management system (IMS). An existing type with the same name is kept and used instead.
INSERT INTO document_types (code, name, normalized_name)
SELECT 'IMS_PROCEDURE', 'روش اجرایی', 'روشاجرایی' FROM (SELECT 1 AS one) seed
WHERE NOT EXISTS (SELECT 1 FROM document_types WHERE normalized_name = 'روشاجرایی' OR code = 'IMS_PROCEDURE');
INSERT INTO document_types (code, name, normalized_name)
SELECT 'WORK_INSTRUCTION', 'دستورالعمل کاری', 'دستورالعملکاری' FROM (SELECT 1 AS one) seed
WHERE NOT EXISTS (SELECT 1 FROM document_types WHERE normalized_name = 'دستورالعملکاری' OR code = 'WORK_INSTRUCTION');
INSERT INTO document_types (code, name, normalized_name)
SELECT 'FORM', 'فرم', 'فرم' FROM (SELECT 1 AS one) seed
WHERE NOT EXISTS (SELECT 1 FROM document_types WHERE normalized_name = 'فرم' OR code = 'FORM');
INSERT INTO document_types (code, name, normalized_name)
SELECT 'MANUAL', 'نظام نامه', 'نظامنامه' FROM (SELECT 1 AS one) seed
WHERE NOT EXISTS (SELECT 1 FROM document_types WHERE normalized_name = 'نظامنامه' OR code = 'MANUAL');
