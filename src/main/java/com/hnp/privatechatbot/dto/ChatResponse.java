package com.hnp.privatechatbot.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Collections;
import java.util.List;

/**
 * JSON response returned by POST /api/chat/send and session management endpoints.
 * On success: {@code success=true}, {@code sessionId} (may differ from request when newly created),
 * {@code sessionTitle}, {@code answer}, and optional grounded {@code citations}.
 * On failure: {@code success=false} and {@code errorMessage}.
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class ChatResponse {

    private Long sessionId;
    private String sessionTitle;
    private String answer;
    private List<ReplyBlock> blocks = List.of();
    private boolean success;
    private String errorMessage;
    private List<RagCitationDto> citations = Collections.emptyList();

    public static ChatResponse success(Long sessionId, String title, String answer) {
        return success(sessionId, title, answer, Collections.emptyList());
    }

    public static ChatResponse success(Long sessionId, String title, String answer, List<RagCitationDto> citations) {
        ChatResponse r = new ChatResponse();
        r.setSessionId(sessionId);
        r.setSessionTitle(title);
        r.setAnswer(answer);
        r.setCitations(citations != null ? citations : Collections.emptyList());
        r.setSuccess(true);
        return r;
    }

    public static ChatResponse error(String message) {
        ChatResponse r = new ChatResponse();
        r.setSuccess(false);
        r.setErrorMessage(message);
        return r;
    }
}
