package com.hnp.privatechatbot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hnp.privatechatbot.dto.CatalogEntry;
import com.hnp.privatechatbot.entity.KnowledgeDocument;
import com.hnp.privatechatbot.repository.DocumentCatalogRepository;
import com.hnp.privatechatbot.repository.DocumentJobRepository;
import org.springframework.transaction.support.TransactionTemplate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Maintains reviewable metadata independently of vector generation and document storage. */
@Service
@RequiredArgsConstructor
@Slf4j
public class DocumentCatalogService {
    private final DocumentCatalogRepository repository;
    private final CatalogEnricher enricher;
    private final DocumentTypeService documentTypes;
    private final DocumentJobRepository jobs;
    private final TransactionTemplate transactions;
    private final org.springframework.context.ApplicationEventPublisher events;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Recover previously indexed files and interrupted catalog writes without OCR or embeddings. */
    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        rebuild(false);
    }

    /** Page through indexed files. A bad cover cannot block the remaining documents. */
    public synchronized int rebuild(boolean refresh) {
        long cursor = 0;
        int saved = 0;
        while (true) {
            var page = repository.pending(cursor, refresh);
            if (page.isEmpty()) return saved;
            for (var doc : page) {
                cursor = doc.id();
                try {
                    if (jobs.queueCatalog(cursor,refresh)) saved++;
                } catch (RuntimeException e) {
                    log.warn("Catalog extraction skipped for document id={} ({})", cursor, e.getClass().getSimpleName());
                }
            }
        }
    }

    /** Read indexed passages outside the publication transaction and preserve reviewed entries. */
    public void processCover(DocumentJobRepository.Ticket ticket, KnowledgeDocument doc) {
        jobs.progress(ticket,"METADATA",25);
        var cover = repository.cover(ticket.id());
        if (cover.isEmpty()) throw new IllegalArgumentException("No indexed cover available");
        var row = CatalogExtractor.extract(ticket.id(),doc.getOriginalFilename(),doc.getChunkCount(),cover);
        var result = ticket.kind().equals("ENRICH") ? enricher.enrich(row,cover) : row;
        transactions.executeWithoutResult(tx -> {
            jobs.lockDocument(ticket.id());
            jobs.progress(ticket,"PUBLISHING",99);
            repository.save(result);
            jobs.complete(ticket);
            changed();
        });
    }

    /** Index the same bounded cover for native uploads and externally supplied chunks. */
    public void indexed(KnowledgeDocument doc, List<Document> chunks) {
        repository.save(CatalogExtractor.extract(doc.getId(), doc.getOriginalFilename(), doc.getChunkCount(),
                chunks.stream().limit(8).toList()));
        changed();
    }

    /** Compare the revisions again once the current transaction is committed. */
    private void changed() {
        events.publishEvent(new DocumentValidityService.CatalogChanged());
    }

    /** Load only live assignments for a request. */
    List<CatalogEntry> visible(long botId, String type, List<String> keys) {
        return repository.select(botId, type, keys);
    }

    /** {@code history} adds superseded revisions, for a question that asks about them. */
    List<CatalogEntry> visible(long botId, String type, List<String> keys, boolean history) {
        return repository.select(botId, type, keys, history);
    }

    /** Limit diagnostic counts to the same scope as the actual retrieval. */
    int countVisible(long botId, String type) {
        return repository.countVisible(botId, type);
    }

    /** Names of all document types by code, for the review form and for questions about a type. */
    public Map<String,String> types() {
        return documentTypes.names();
    }

    /** Admin page projection keyed by physical file ID. */
    public Map<Long,CatalogEntry> entries() {
        return repository.all().stream().collect(Collectors.toMap(CatalogEntry::id, Function.identity()));
    }

    /** The same projection for one page of the document list. */
    public Map<Long,CatalogEntry> entries(java.util.Collection<Long> ids) {
        return repository.forDocuments(ids).stream().collect(Collectors.toMap(CatalogEntry::id, Function.identity()));
    }

    /** A human correction takes precedence over subsequent extraction and reindexing. */
    public void verify(long id, List<String> types, String number, String title, String subject, String revision,
                       String location, String summary, String keywords, String attributes) {
        if (types.isEmpty() || !types().keySet().containsAll(types) || number.length() > 100 || title.isBlank()
                || title.length() > 500 || subject.length() > 1000 || revision.length() > 50
                || location.length() > 100 || summary.length() > 2000 || keywords.length() > 500
                || attributes.length() > 4000) throw new IllegalArgumentException("Invalid document metadata");
        try {
            if (!JSON.readTree(attributes).isObject()) throw new IllegalArgumentException("Expected a JSON object");
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("Invalid attribute JSON", e);
        }
        // The main type groups the files of one logical document, so it only changes when it was deselected.
        String previous = repository.mainType(id);
        String type = types.contains(previous) ? previous : types.getFirst();
        repository.save(new CatalogEntry(id, "", 0, type, number.strip(), CatalogExtractor.key(number),
                title.strip(), subject.strip(), revision.strip(), summary.strip(), keywords.strip(),
                attributes, 100, true, location.strip(), types));
        changed();
    }
}
