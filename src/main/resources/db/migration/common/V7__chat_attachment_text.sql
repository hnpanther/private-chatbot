-- Text extracted from a private chat file. It stays on the attachment row and is never a knowledge document.

ALTER TABLE chat_attachments ADD COLUMN extracted_text text;
ALTER TABLE chat_attachments ADD COLUMN failure_message varchar(500);
