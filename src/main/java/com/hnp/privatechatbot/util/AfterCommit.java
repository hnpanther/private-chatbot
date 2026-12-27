package com.hnp.privatechatbot.util;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Runs an action that cannot be rolled back, such as the deletion of a file, only after the database change is final.
 * A failed transaction then leaves the file in place. In the opposite case a file without a row may stay on the disk,
 * which wastes space but loses nothing.
 */
public final class AfterCommit {

    private AfterCommit() {
    }

    /** Without a transaction the action runs at once. */
    public static void run(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
