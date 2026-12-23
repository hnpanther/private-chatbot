package com.hnp.privatechatbot.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/** Document types that an administrator can choose in the document catalog. */
@Repository
@RequiredArgsConstructor
public class DocumentTypeRepository {

    private final JdbcTemplate db;

    /** A type and the number of documents that use it. */
    public record DocumentType(String code, String name, int documents) {}

    /** All types by name. The general type is last. */
    public List<DocumentType> findAll() {
        return db.query("""
                SELECT t.code, t.name, (SELECT count(*) FROM document_type_links l WHERE l.type_code = t.code) AS documents
                FROM document_types t ORDER BY CASE WHEN t.code = 'OTHER' THEN 1 ELSE 0 END, t.name
                """, (rs, i) -> new DocumentType(rs.getString("code"), rs.getString("name"), rs.getInt("documents")));
    }

    /** Fails with a duplicate key error when another type has the same normalized name. */
    public void insert(String code, String name, String normalizedName) {
        db.update("INSERT INTO document_types (code, name, normalized_name) VALUES (?, ?, ?)", code, name, normalizedName);
    }

    public int rename(String code, String name, String normalizedName) {
        return db.update("UPDATE document_types SET name = ?, normalized_name = ? WHERE code = ?", name, normalizedName, code);
    }

    /** The foreign key of the links refuses this while a document uses the type. */
    public int delete(String code) {
        return db.update("DELETE FROM document_types WHERE code = ?", code);
    }
}
