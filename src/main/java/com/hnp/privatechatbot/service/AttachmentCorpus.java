package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AttachmentChunk;
import com.hnp.privatechatbot.entity.AttachmentState;
import com.hnp.privatechatbot.entity.ChatAttachment;
import com.hnp.privatechatbot.entity.ChatSession;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.AttachmentChunkRepository;
import com.hnp.privatechatbot.repository.ChatAttachmentRepository;
import com.hnp.privatechatbot.service.tika.SmartTextChunker;
import com.hnp.privatechatbot.service.tika.SmartTextChunker.SourceUnit;
import com.hnp.privatechatbot.service.tika.SmartTextChunker.TextChunk;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Builds the private passage index from extracted attachment text.
 * Embeddings are attempted after the rows commit and are optional.
 */
@Service
@Slf4j
public class AttachmentCorpus {

    private final AttachmentChunkRepository chunks;
    private final ChatAttachmentRepository attachments;
    private final AttachmentVectorSearch vectors;
    private final TransactionOperations transactions;

    @Value("${app.chat.attachment.chunk-chars:900}")
    private int chunkChars = 900;

    public AttachmentCorpus(AttachmentChunkRepository chunks,
                            ChatAttachmentRepository attachments,
                            AttachmentVectorSearch vectors,
                            TransactionOperations transactions) {
        this.chunks = chunks;
        this.attachments = attachments;
        this.vectors = vectors;
        this.transactions = transactions;
    }

    /**
     * Replaces every passage of one file. A file without text keeps an empty index.
     * Embedding runs after the rows commit so a provider outage cannot roll them back.
     */
    public void reindex(String attachmentId) {
        List<AttachmentVectorSearch.PassageVector> pending = transactions.execute(status -> write(attachmentId));
        if (pending != null && !pending.isEmpty()) {
            vectors.store(pending);
        }
    }

    private List<AttachmentVectorSearch.PassageVector> write(String attachmentId) {
        ChatAttachment file = attachments.findById(attachmentId).orElse(null);
        chunks.deleteByAttachment_Id(attachmentId);
        if (file == null || file.getState() != AttachmentState.READY
                || file.getExtractedText() == null || file.getExtractedText().isBlank()) {
            return List.of();
        }
        List<TextChunk> slices = SmartTextChunker.chunkUnits(
                List.of(new SourceUnit(1, "", file.getExtractedText())), chunkChars, Math.min(120, chunkChars / 4));
        List<AttachmentChunk> rows = new ArrayList<>();
        List<AttachmentVectorSearch.PassageVector> pending = new ArrayList<>();
        for (TextChunk slice : slices) {
            AttachmentChunk row = new AttachmentChunk();
            row.setId(UUID.randomUUID().toString());
            row.setAttachment(file);
            row.setOwner(file.getOwner());
            row.setSession(file.getSession());
            row.setChunkIndex(slice.index());
            row.setLocation("بخش " + (slice.index() + 1));
            row.setContent(slice.text());
            row.setSearchText(RagLookup.fold(slice.text()));
            rows.add(row);
            pending.add(new AttachmentVectorSearch.PassageVector(row.getId(), slice.text()));
        }
        chunks.saveAll(rows);
        return pending;
    }

    /** Points already indexed passages at the conversation that claimed the draft. */
    @Transactional
    public void bind(ChatSession session, Collection<String> attachmentIds) {
        if (session == null || attachmentIds == null || attachmentIds.isEmpty()) {
            return;
        }
        List<AttachmentChunk> rows = chunks.findByOwnerAndAttachment_IdInOrderByChunkIndexAsc(
                session.getUser(), attachmentIds);
        for (AttachmentChunk row : rows) {
            row.setSession(session);
        }
        chunks.saveAll(rows);
    }

    /** Loads passages only for attachments the caller has already authorized. */
    @Transactional(readOnly = true)
    public List<AttachmentRanking.Passage> load(User owner, List<String> attachmentIds) {
        if (owner == null || attachmentIds == null || attachmentIds.isEmpty()) {
            return List.of();
        }
        List<AttachmentRanking.Passage> passages = new ArrayList<>();
        for (AttachmentChunk row : chunks.findByOwnerAndAttachment_IdInOrderByChunkIndexAsc(owner, attachmentIds)) {
            ChatAttachment file = row.getAttachment();
            if (file == null || file.getState() != AttachmentState.READY) {
                continue;
            }
            String sha = file.getSha256() == null ? "" : file.getSha256();
            passages.add(new AttachmentRanking.Passage(
                    row.getId(), file.getId(), file.getDisplayName(),
                    sha.length() <= 12 ? sha : sha.substring(0, 12),
                    row.getChunkIndex(), row.getLocation() == null ? "" : row.getLocation(),
                    row.getContent()));
        }
        return passages;
    }

    @Transactional(readOnly = true)
    public boolean indexed(String attachmentId) {
        return chunks.countByAttachment_Id(attachmentId) > 0;
    }
}
