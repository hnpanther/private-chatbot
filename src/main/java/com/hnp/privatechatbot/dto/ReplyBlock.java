package com.hnp.privatechatbot.dto;

/** Validated widget payload and its half-open range within the original normalized Markdown. */
public record ReplyBlock(String type, int start, int end, Object data) {}
