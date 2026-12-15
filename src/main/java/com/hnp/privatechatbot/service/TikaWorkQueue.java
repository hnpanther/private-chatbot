package com.hnp.privatechatbot.service;

import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The single worker that may talk to Apache Tika. Knowledge documents and private chat files
 * both submit here, so one of each cannot be in flight together. A request thread that extracts
 * immediately takes the same lock the worker holds while a file is open.
 *
 * <p>Plain UTF-8 files also take the lock, but they never call Tika. When Tika is down the caller
 * leaves its row queued and schedules another pass on this same thread.
 */
@Component
public class TikaWorkQueue {

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "tika-fifo-worker");
        thread.setDaemon(true);
        return thread;
    });

    /** Held for the whole of one file, including a synchronous reindex on a request thread. */
    private final Object lock = new Object();

    private final AtomicBoolean acceptJobs = new AtomicBoolean(true);

    /** Unit tests that construct a service by hand turn this off so nothing is queued. */
    public void setAcceptJobs(boolean acceptJobs) {
        this.acceptJobs.set(acceptJobs);
    }

    /** Runs {@code job} on the single worker. Jobs already on that thread run one after another. */
    public void submit(Runnable job) {
        if (!acceptJobs.get() || job == null) {
            return;
        }
        executor.execute(job);
    }

    /** Runs {@code job} on the single worker after at least {@code delaySeconds}. */
    public void schedule(Runnable job, int delaySeconds) {
        if (!acceptJobs.get() || job == null) {
            return;
        }
        executor.schedule(job, Math.max(2, delaySeconds), TimeUnit.SECONDS);
    }

    /**
     * Runs {@code job} while no other file is being extracted. Safe to call from the worker and
     * from a request thread. Runtime exceptions propagate; checked IO exceptions propagate as
     * {@link java.io.UncheckedIOException}.
     */
    public <T> T exclusive(Callable<T> job) {
        synchronized (lock) {
            try {
                return job.call();
            } catch (RuntimeException e) {
                throw e;
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        acceptJobs.set(false);
        executor.shutdownNow();
    }
}
