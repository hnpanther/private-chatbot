package com.hnp.privatechatbot.report;

/** A report could not run. The database message is kept for the full administrator and is never sent to a chat user. */
public class ReportUnavailableException extends RuntimeException {

    /** What the user can do about the failure depends on its kind. */
    public enum Reason { UNREACHABLE, TIMEOUT, FAILED }

    private final Reason reason;

    public ReportUnavailableException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public Reason getReason() {
        return reason;
    }
}
