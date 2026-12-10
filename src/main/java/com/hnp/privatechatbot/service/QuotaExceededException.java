package com.hnp.privatechatbot.service;

/**
 * Thrown when a user has exhausted their effective daily or monthly token quota
 * (resolved across User -> Group/Role -> Global App Setting).
 */
public class QuotaExceededException extends RuntimeException {

    public QuotaExceededException(String message) {
        super(message);
    }
}
