package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.AttachmentChunk;
import com.hnp.privatechatbot.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;

/** Owner-scoped passages of private chat files. */
public interface AttachmentChunkRepository extends JpaRepository<AttachmentChunk, String> {

    List<AttachmentChunk> findByOwnerAndAttachment_IdInOrderByChunkIndexAsc(User owner, Collection<String> attachmentIds);

    long countByAttachment_Id(String attachmentId);

    @Modifying
    @Transactional
    void deleteByAttachment_Id(String attachmentId);
}
