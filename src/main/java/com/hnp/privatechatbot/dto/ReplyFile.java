package com.hnp.privatechatbot.dto;

/**
 * Bytes of one reply export. The server chooses the filename.
 * Nothing in this record is written to disk.
 */
public record ReplyFile(byte[] bytes, String filename, String mediaType) {
}
