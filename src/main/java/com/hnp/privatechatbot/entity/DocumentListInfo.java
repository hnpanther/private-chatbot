package com.hnp.privatechatbot.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.Subselect;
import org.hibernate.annotations.Synchronize;

/**
 * Read-only view of the catalog title, types and job state of a document. These tables are maintained through JDBC,
 * and this mapping lets the document list search and filter by them in the same query as the access rules.
 */
@Entity
@Immutable
@Subselect("""
        SELECT d.id AS document_id, m.title AS title, m.document_number AS document_number, j.state AS job_state,
               (SELECT string_agg(t.name, ' ') FROM document_type_links l
                JOIN document_types t ON t.code = l.type_code WHERE l.document_id = d.id) AS type_names
        FROM knowledge_documents d
        LEFT JOIN document_metadata m ON m.document_id = d.id
        LEFT JOIN document_jobs j ON j.document_id = d.id
        """)
@Synchronize({"knowledge_documents", "document_metadata", "document_jobs", "document_types", "document_type_links"})
@Getter
@NoArgsConstructor
public class DocumentListInfo {

    @Id
    @Column(name = "document_id")
    private Long documentId;

    @Column(name = "title")
    private String title;

    @Column(name = "document_number")
    private String documentNumber;

    /** Names of all types of the document, separated by spaces. */
    @Column(name = "type_names")
    private String typeNames;

    /** Null when the document has no job row. */
    @Column(name = "job_state")
    private String jobState;
}
