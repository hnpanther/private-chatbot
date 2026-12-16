package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.AttachmentFormat;
import com.hnp.privatechatbot.entity.AttachmentState;
import com.hnp.privatechatbot.entity.ChatAttachment;
import com.hnp.privatechatbot.repository.ChatAttachmentRepository;
import com.hnp.privatechatbot.service.tika.PersianTextNormalizer;
import com.hnp.privatechatbot.service.tika.TextQuality;
import com.hnp.privatechatbot.service.tika.TikaClient;
import com.hnp.privatechatbot.service.tika.TikaReading;
import com.hnp.privatechatbot.storage.StorageUnavailableException;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reads private chat files on the shared {@link TikaWorkQueue}. Plain text never calls Tika.
 * PDF and Office files do, one at a time, and stay {@link AttachmentState#QUEUED} when Tika is
 * down. Excel and CSV are counted locally into a small profile. The text stays on the
 * attachment row and is never copied into the knowledge base.
 */
@Service
@Slf4j
public class ChatAttachmentExtractionService {

    /** Read locally. These must still drain when Tika itself is down. */
    private static final Set<AttachmentFormat> LOCAL = EnumSet.of(
            AttachmentFormat.TXT, AttachmentFormat.MARKDOWN, AttachmentFormat.CSV, AttachmentFormat.XLSX);

    private final ChatAttachmentRepository attachments;
    private final DocumentStorageService storage;
    private final TikaClient tikaClient;
    private final TikaWorkQueue tikaQueue;
    private final TransactionTemplate transactions;
    private final AtomicBoolean retryScheduled = new AtomicBoolean(false);
    private AttachmentCorpus corpus;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCorpus(AttachmentCorpus corpus) {
        this.corpus = corpus;
    }

    @Value("${app.tika.enabled:true}")
    private boolean tikaEnabled = true;

    @Value("${app.tika.ocr-enabled:true}")
    private boolean tikaOcrEnabled = true;

    @Value("${app.tika.max-characters:2000000}")
    private long maxCharacters = 2_000_000L;

    /** One spreadsheet scan stops here so a single upload cannot hold the shared worker. */
    @Value("${app.table.max-scan-rows:200000}")
    private int maxScanRows = 200_000;

    @Value("${app.tika.retry-delay-seconds:15}")
    private int retryDelaySeconds = 15;

    public ChatAttachmentExtractionService(ChatAttachmentRepository attachments,
                                           DocumentStorageService storage,
                                           TikaClient tikaClient,
                                           TikaWorkQueue tikaQueue,
                                           PlatformTransactionManager transactions) {
        this.attachments = attachments;
        this.storage = storage;
        this.tikaClient = tikaClient;
        this.tikaQueue = tikaQueue;
        this.transactions = new TransactionTemplate(transactions);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Puts a file left in {@link AttachmentState#EXTRACTING} back on the queue after a restart. */
    @PostConstruct
    public void resumeInterruptedExtractions() {
        try {
            transactions.executeWithoutResult(status -> {
                for (ChatAttachment row : attachments.findByStateOrderByCreatedAtAsc(AttachmentState.EXTRACTING)) {
                    row.setState(AttachmentState.QUEUED);
                    row.setUpdatedAt(LocalDateTime.now());
                }
            });
            tikaQueue.submit(this::drain);
        } catch (Exception e) {
            log.debug("Skipping private-file extraction resume: {}", e.getMessage());
        }
    }

    /** Schedules a drain after the upload transaction commits, so the worker can see the row. */
    public void enqueue() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    tikaQueue.submit(ChatAttachmentExtractionService.this::drain);
                }
            });
            return;
        }
        tikaQueue.submit(this::drain);
    }

    /**
     * Extracts every queued private file, oldest first. After one Tika outage, later Tika files
     * wait for the retry instead of each opening a connection that will fail.
     */
    public void drain() {
        List<String> ids = transactions.execute(status ->
                attachments.findByStateOrderByCreatedAtAsc(AttachmentState.QUEUED).stream()
                        .map(ChatAttachment::getId)
                        .toList());
        if (ids == null || ids.isEmpty()) {
            return;
        }
        boolean deferred = false;
        for (String id : ids) {
            AttachmentFormat format = transactions.execute(status ->
                    attachments.findById(id).map(ChatAttachment::getFormat).orElse(null));
            if (format == null) {
                continue;
            }
            if (deferred && !LOCAL.contains(format)) {
                continue;
            }
            if (extract(id) == Outcome.DEFERRED) {
                deferred = true;
            }
        }
        if (deferred) {
            scheduleRetry();
        }
    }

    private Outcome extract(String id) {
        Snapshot snapshot = transactions.execute(status -> {
            ChatAttachment row = attachments.findById(id).orElse(null);
            if (row == null || row.getState() != AttachmentState.QUEUED) {
                return null;
            }
            row.setState(AttachmentState.EXTRACTING);
            row.setFailureMessage(null);
            row.setUpdatedAt(LocalDateTime.now());
            return new Snapshot(row.getId(), row.getStorageKey(), row.getFormat(), row.getSizeBytes(), row.getDisplayName());
        });
        if (snapshot == null) {
            return Outcome.DONE;
        }
        try {
            String text = tikaQueue.exclusive(() -> read(snapshot));
            if (text == null || text.isBlank()) {
                mark(id, AttachmentState.FAILED, null, "متن قابل استخراجی در این فایل یافت نشد");
                return Outcome.DONE;
            }
            mark(id, AttachmentState.READY, text, null);
            if (corpus != null) {
                corpus.reindex(id);
            }
            return Outcome.DONE;
        } catch (UncheckedIOException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof TikaClient.Unavailable || StorageUnavailableException.findIn(e).isPresent()) {
                mark(id, AttachmentState.QUEUED, null,
                        "در صف انتظار؛ استخراج به‌محض آماده‌شدن سرویس دوباره انجام می‌شود");
                return Outcome.DEFERRED;
            }
            if (cause instanceof TikaClient.Refused) {
                mark(id, AttachmentState.FAILED, null, "قالب فایل قابل خواندن نیست");
                return Outcome.DONE;
            }
            log.warn("Private file {} could not be read: {}", id, cause.getMessage());
            mark(id, AttachmentState.FAILED, null, "استخراج متن این فایل ممکن نشد");
            return Outcome.DONE;
        } catch (OcrDisabled e) {
            mark(id, AttachmentState.FAILED, null, ChatImageText.OCR_DISABLED);
            return Outcome.DONE;
        } catch (RuntimeException e) {
            log.warn("Private file {} could not be read: {}", id, e.getMessage());
            mark(id, AttachmentState.FAILED, null, "استخراج متن این فایل ممکن نشد");
            return Outcome.DONE;
        }
    }

    private String read(Snapshot row) throws IOException, InterruptedException {
        if (row.format() != null && row.format().isImage()) {
            return readImage(row);
        }
        if (row.format() == AttachmentFormat.CSV || row.format() == AttachmentFormat.XLSX) {
            try (InputStream in = storage.openStream(row.storageKey())) {
                TabularTable.TableScan scan = TabularTable.scan(in, row.format().getExtension(), maxScanRows, maxScanRows);
                String profile = TabularTable.chatText(scan, row.displayName());
                if (!profile.isBlank()) {
                    return profile;
                }
            } catch (IOException e) {
                log.warn("Structured table read failed for {}: {}", row.id(), e.getMessage());
                if (row.format() == AttachmentFormat.XLSX) {
                    throw e;
                }
            }
        }
        if (LOCAL.contains(row.format()) && row.format() != AttachmentFormat.XLSX) {
            try (InputStream in = storage.openStream(row.storageKey())) {
                return readUtf8(in);
            }
        }
        if (!tikaEnabled) {
            throw new TikaClient.Refused("Apache Tika is disabled");
        }
        try {
            TikaReading reading = tikaClient.read(
                    TikaClient.Lane.TEXT, null,
                    () -> openUnchecked(row.storageKey()),
                    row.sizeBytes(), row.format().getMediaType(), row.format().getExtension(), maxCharacters);
            String text = join(reading);
            if (row.format() == AttachmentFormat.PDF) {
                text = pdfText(row, text);
            }
            return limit(PersianTextNormalizer.normalize(text));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TikaClient.Unavailable("extraction interrupted", e);
        }
    }

    /**
     * Images use the OCR lane only. A disabled OCR service fails the row.
     * An empty region stays as a readable notice so the turn can continue.
     */
    private String readImage(Snapshot row) throws IOException, InterruptedException {
        if (!tikaOcrEnabled) {
            throw new OcrDisabled();
        }
        try {
            TikaReading ocr = tikaClient.read(
                    TikaClient.Lane.OCR, "ocr-only",
                    () -> openUnchecked(row.storageKey()),
                    row.sizeBytes(), row.format().getMediaType(), row.format().getExtension(), maxCharacters);
            return limit(PersianTextNormalizer.normalize(ChatImageText.compose(ocr)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TikaClient.Unavailable("extraction interrupted", e);
        }
    }

    /** OCR was turned off. The worker must not leave the image queued. */
    private static final class OcrDisabled extends RuntimeException {
    }

    private String pdfText(Snapshot row, String textLayer) throws IOException, InterruptedException {
        TextQuality.Score score = TextQuality.score(textLayer);
        if (score.verdict() == TextQuality.Verdict.REVERSED) {
            return TextQuality.repaired(textLayer);
        }
        boolean weak = textLayer == null || textLayer.isBlank() || score.verdict() == TextQuality.Verdict.GARBAGE;
        if (!weak || !tikaOcrEnabled) {
            return textLayer == null ? "" : textLayer;
        }
        TikaReading ocr = tikaClient.read(
                TikaClient.Lane.OCR, "ocr-only",
                () -> openUnchecked(row.storageKey()),
                row.sizeBytes(), "application/pdf", "pdf", maxCharacters);
        return join(ocr);
    }

    private String readUtf8(InputStream in) throws IOException {
        int budget = (int) Math.min(Integer.MAX_VALUE, Math.max(1, maxCharacters) * 4L);
        String text = new String(in.readNBytes(budget), StandardCharsets.UTF_8);
        return limit(PersianTextNormalizer.normalize(text));
    }

    private String limit(String text) {
        if (text == null) {
            return "";
        }
        if (maxCharacters > 0 && text.length() > maxCharacters) {
            return text.substring(0, (int) maxCharacters);
        }
        return text;
    }

    private static String join(TikaReading reading) {
        StringBuilder out = new StringBuilder();
        for (TikaReading.Unit unit : reading.units()) {
            String part = unit.layer();
            if ((part == null || part.isBlank()) && unit.ocr() != null) {
                part = unit.ocr();
            }
            if (part == null || part.isBlank()) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append('\n');
            }
            out.append(part);
        }
        return out.toString();
    }

    private InputStream openUnchecked(String storageKey) {
        try {
            return storage.openStream(storageKey);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void mark(String id, AttachmentState state, String text, String failure) {
        transactions.executeWithoutResult(status -> {
            ChatAttachment row = attachments.findById(id).orElse(null);
            if (row == null || row.getState() == AttachmentState.EXPIRED || row.getState() == AttachmentState.DELETING) {
                return;
            }
            row.setState(state);
            row.setExtractedText(text);
            row.setFailureMessage(failure == null ? null : failure.substring(0, Math.min(failure.length(), 500)));
            row.setUpdatedAt(LocalDateTime.now());
        });
    }

    private void scheduleRetry() {
        if (retryScheduled.compareAndSet(false, true)) {
            int delay = Math.max(2, retryDelaySeconds);
            log.info("Scheduling private-file Tika retry in {} second(s)", delay);
            tikaQueue.schedule(() -> {
                retryScheduled.set(false);
                drain();
            }, delay);
        }
    }

    private enum Outcome {
        DONE,
        DEFERRED
    }

    private record Snapshot(String id, String storageKey, AttachmentFormat format, long sizeBytes, String displayName) {
    }
}
