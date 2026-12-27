package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.util.ControlledDocument;
import com.hnp.privatechatbot.dto.CatalogEntry;
import com.hnp.privatechatbot.dto.RagCitationDto;
import com.hnp.privatechatbot.dto.RagCitationDto.Method;
import com.hnp.privatechatbot.repository.RagTextRepository;
import com.hnp.privatechatbot.service.LlmService.RagRetrievalResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import org.springframework.stereotype.Service;
import java.util.*;
import java.util.stream.Collectors;

/** Resolve authorized logical documents before selecting passages from each requested group. */
@Service
@RequiredArgsConstructor
@Slf4j
public class CatalogRetrieval {
    // Scale both relevance signals equally. Rank breaks near ties and rewards corroboration.
    private static final double RELEVANCE_WEIGHT = 0.5;
    private static final int RANK_OFFSET = 5;
    private final DocumentCatalogService catalog;
    private final RagTextRepository text;

    /** The chatbot, and the documents one person may read there or null without a limit. */
    record Scope(long bot, Set<Long> allowed) {}

    /** Every catalog answer starts here, so a limited person sees no other document in a list, a count or a message. */
    private List<CatalogEntry> visible(Scope scope, String type, List<String> keys, boolean history) {
        List<CatalogEntry> found = history ? catalog.visible(scope.bot(), type, keys, true) : catalog.visible(scope.bot(), type, keys);
        return scope.allowed() == null ? found : found.stream().filter(e -> scope.allowed().contains(e.id())).toList();
    }

    private int countVisible(Scope scope, String type) {
        return scope.allowed() == null ? catalog.countVisible(scope.bot(), type) : visible(scope, type, List.of(), false).size();
    }

    RagRetrievalResult route(long bot, String question, VectorStore vectors, int budget, double threshold) {
        return route(new Scope(bot, null), question, vectors, budget, threshold);
    }

    /** Return null for ordinary chat so hybrid and directory paths stay intact. */
    RagRetrievalResult route(Scope bot, String question, VectorStore vectors, int budget, double threshold) {
        Map<String, String> types = catalog.types();
        CatalogQuery query = CatalogQuery.parse(question, types);
        if (query == null) return null;
        if (!query.keys().isEmpty() && !query.type().isBlank() && query.keys().stream().allMatch(k -> k.matches("[a-z].*"))) {
            // A full code identifies the document. The type named in the question is often used loosely.
            var typed = visible(bot, query.type(), query.keys(), true);
            boolean incomplete = query.keys().stream().anyMatch(k -> typed.stream().noneMatch(e -> e.key().equals(k)));
            if (incomplete) query = new CatalogQuery(query.intent(), "", query.keys(), query.search());
        }
        if (!query.type().isBlank() && !types.containsKey(query.type())) {
            // The administrator deleted this built-in type, so only the document number can still be used.
            if (query.keys().isEmpty()) return null;
            query = new CatalogQuery(query.intent(), "", query.keys(), query.search());
        }
        return answer(query, types, bot, question, vectors, budget, threshold);
    }

    private RagRetrievalResult answer(CatalogQuery query, Map<String, String> types, Scope bot, String question,
                                      VectorStore vectors, int budget, double threshold) {
        if (query.keys().size() > budget) return direct("برای مقایسه، تعداد کمتری سند را در هر درخواست انتخاب کنید.");
        DocumentHistory history = DocumentHistory.of(question);
        List<CatalogEntry> visible = history.asked() ? visible(bot, query.type(), query.keys(), true)
                : visible(bot, query.type(), query.keys(), false);
        if (history.obsolete() && query.keys().isEmpty()) {
            visible = visible.stream().filter(CatalogEntry::superseded).toList();
        }
        var groups = new LinkedHashMap<String,List<CatalogEntry>>();
        for (var entry : visible) {
            if (query.keys().isEmpty() || query.keys().contains(entry.key())) {
                // The Word and PDF files of one controlled document can have different types.
                String group = ControlledDocument.isCode(entry.number()) ? "code/" + entry.key() : entry.group(query.type());
                groups.computeIfAbsent(group, ignored -> new ArrayList<>()).add(entry);
            }
        }
        groups.replaceAll((name, files) -> new ArrayList<>(history.select(files)));
        if (!history.asked() && !query.keys().isEmpty() && onlySuperseded(bot, query, groups.values())) {
            return direct("نسخهٔ معتبری از این سند در دسترس نیست و نسخهٔ موجود منسوخ شده است. "
                    + "برای دیدن محتوای آن، در سؤال خود بنویسید «نسخهٔ منسوخ».");
        }
        // The name of an added type can be an ordinary word, so a miss continues with the normal search.
        if (groups.isEmpty() && !query.type().isBlank() && !CatalogExtractor.TYPES.containsKey(query.type())) return null;
        if (groups.isEmpty() && query.type().isBlank() && !query.keys().isEmpty()) return null;
        if (query.keys().stream().anyMatch(k -> groups.values().stream().noneMatch(g -> g.getFirst().key().equals(k)))) {
            return direct("برای یک یا چند شمارهٔ درخواستی سندی در دسترس پیدا نشد.");
        }
        if (!query.keys().isEmpty() && groups.size() > query.keys().size()) {
            return direct("این شماره در چند نوع سند وجود دارد. لطفاً نوع سند را هم مشخص کنید.");
        }
        if (groups.isEmpty()) return direct("در فهرست اسناد در دسترس موردی پیدا نشد.");

        List<RagCitationDto> citations = new ArrayList<>();
        List<String> rows = new ArrayList<>();
        List<String> passages = new ArrayList<>();
        // The same texts for users who may not see the sources.
        List<String> concealedRows = new ArrayList<>();
        List<String> concealedPassages = new ArrayList<>();
        int files = 0, chunks = 0;
        // Comparing just the registered topics does not require passage retrieval.
        boolean topicsOnly = query.intent() == CatalogQuery.Intent.COMPARE
                && RagLookup.parse("", query.search()).words().stream()
                .allMatch(w -> Set.of("موضوع", "عنوان", "موضوعات").contains(w));
        boolean qa = query.intent() == CatalogQuery.Intent.DOCUMENT_QA
                || (query.intent() == CatalogQuery.Intent.COMPARE && !topicsOnly);
        boolean hasEvidence = false;
        int remaining = budget;
        int left = groups.size();
        for (var group : groups.values()) {
            files += group.size();
            chunks += group.stream().mapToInt(CatalogEntry::chunks).sum();
            group.sort(Comparator.comparing(CatalogEntry::verified).thenComparing(CatalogEntry::confidence)
                    .thenComparing(CatalogEntry::revisionNumber).thenComparing(CatalogEntry::revision).reversed());
            CatalogEntry best = group.getFirst();
            String number = best.number().isBlank() ? best.title() : best.number();
            String subject = best.subject().isBlank() ? "موضوع ثبت نشده" : best.subject();
            String state = best.superseded() ? " (منسوخ" + (best.revision().isBlank() ? "" : "، ویرایش " + literal(best.revision())) + ")" : "";
            rows.add("- " + literal(number) + " — " + literal(subject) + state);
            // An automatic title is the file name, so a list shows it only after an administrator verified it.
            // Answers from the text of a document never need its title.
            String label = !best.number().isBlank() ? best.number()
                    : qa ? "Document " + (concealedRows.size() + 1)
                    : best.verified() ? best.title() : "سند بدون شماره";
            concealedRows.add("- " + literal(label) + " — " + literal(subject) + state);
            for (var entry : group) {
                citations.add(new RagCitationDto(entry.filename(), place(entry, entry.location()),
                        entry.number() + " " + entry.subject(), entry.id(), Set.of(Method.METADATA)));
            }
            if (!qa) continue;
            if (best.verified() && (!best.summary().isBlank() || !best.attributes().strip().equals("{}"))) {
                hasEvidence = true;
                // Reviewed fields remain attributable even if the source passage is not among the top hits.
                String reviewed = "] " + (best.superseded() ? DocumentHistory.mark("", best.revision()) : "")
                        + best.summary() + "\n" + best.attributes();
                passages.add("[" + number + reviewed);
                concealedPassages.add("[" + label + reviewed);
            }
            var hits = byRevision(group, query, question, vectors, Math.max(1, remaining / left--), threshold);
            remaining -= hits.size();
            hasEvidence |= !hits.isEmpty();
            if (hits.isEmpty() && !best.verified()) {
                passages.add(number + " — شواهد کافی پیدا نشد.");
                concealedPassages.add(label + " — شواهد کافی پیدا نشد.");
            }
            for (Hit hit : hits) {
                var doc = hit.doc();
                var entry = hit.entry();
                String content = CatalogExtractor.repairHeader(entry.filename(), doc.getText());
                String cleanBody = CatalogExtractor.repairHeader(entry.filename(), CatalogExtractor.stripContextHeader(doc)).strip();
                String untitled = CatalogExtractor.withoutTitle(doc, content);
                if (entry.superseded()) {
                    content = DocumentHistory.mark(content, entry.revision());
                    untitled = DocumentHistory.mark(untitled, entry.revision());
                }
                String location = place(entry, CatalogExtractor.location(doc));
                passages.add("[" + number + " | " + location + "]\n" + content);
                concealedPassages.add("[" + label + "]\n" + untitled);
                citations.add(new RagCitationDto(entry.filename(), location,
                        cleanBody.substring(0, Math.min(220, cleanBody.length())), entry.id(), hit.methods(), hit.score()));
            }
        }
        String count = groups.size() + " " + types.getOrDefault(query.type(), "سند") + " در " + files + " فایل";
        String inventory = String.join("\n", rows);
        String concealedInventory = String.join("\n", concealedRows);
        String answer = switch (query.intent()) {
            case COUNT -> count;
            case LIST -> count + "\n\n" + inventory;
            case IDENTIFIER -> inventory;
            case DOCUMENT_QA, COMPARE -> topicsOnly ? inventory : !hasEvidence ? "در اسناد انتخاب‌شده شواهد کافی پیدا نشد." : null;
        };
        var trace = new RagCitationDto.Diagnostics(query.intent().name(), query.type(),
                String.join(", ", query.keys()), query.keys().isEmpty() ? visible.size() : countVisible(bot, query.type()),
                groups.size(), files, chunks,
                citations.size() - files, answer == null);
        citations.set(0, citations.getFirst().withDiagnostics(trace));
        String context = answer == null ? inventory + "\n\n" + String.join("\n\n", passages) : "";
        String concealed = answer == null ? concealedInventory + "\n\n" + String.join("\n\n", concealedPassages)
                : answer.replace(inventory, concealedInventory);
        return new RagRetrievalResult(context, List.copyOf(citations), answer).concealedAs(concealed);
    }

    /** Every requested number exists, but only in revisions that are no longer valid. */
    private boolean onlySuperseded(Scope bot, CatalogQuery query, java.util.Collection<List<CatalogEntry>> valid) {
        var missing = query.keys().stream().filter(k -> valid.stream().noneMatch(g -> g.getFirst().key().equals(k))).toList();
        return !missing.isEmpty() && visible(bot, query.type(), missing, true).stream().anyMatch(CatalogEntry::superseded);
    }

    private static String place(CatalogEntry entry, String location) {
        return entry.superseded() ? (location + " (منسوخ)").strip() : location;
    }

    /** A comparison of revisions needs passages of both sides, so each side has its own share of the budget. */
    private List<Hit> byRevision(List<CatalogEntry> group, CatalogQuery query, String question,
                                 VectorStore vectors, int limit, double threshold) {
        var revisions = group.stream().collect(Collectors.groupingBy(CatalogEntry::revisionNumber,
                java.util.TreeMap::new, Collectors.toList()));
        if (revisions.size() < 2 || group.stream().noneMatch(CatalogEntry::superseded)) {
            return ranked(group, query, question, vectors, limit, threshold);
        }
        List<Hit> hits = new ArrayList<>();
        for (var files : revisions.descendingMap().values()) {
            hits.addAll(ranked(files, query, question, vectors, Math.max(1, limit / revisions.size()), threshold));
        }
        return hits;
    }

    /** Keep catalog fields from producing Markdown links or code blocks. */
    private static String literal(String value) {
        return value.replaceAll("[\\r\\n\\x60<>\\[\\]*|]", " ").strip();
    }

    /** Never guess missing or ambiguous identifiers. */
    private static RagRetrievalResult direct(String value) {
        return new RagRetrievalResult("", List.of(), value);
    }

    /** A ranked source passage with retrieval provenance. */
    private record Hit(Document doc, CatalogEntry entry, Set<Method> methods, Double score, double rank) {}

    /** Rerank offline by query coverage, reciprocal rank and corroboration across search paths. */
    private List<Hit> ranked(List<CatalogEntry> group, CatalogQuery query, String question,
                             VectorStore vectors, int limit, double threshold) {
        var entries = group.stream().collect(Collectors.toMap(CatalogEntry::id, e -> e));
        List<Long> ids = group.stream().map(CatalogEntry::id).sorted().toList();
        List<String> words = RagLookup.parse("", query.search()).words();
        int candidates = Math.max(20, limit * 5);
        var hits = new LinkedHashMap<String,Hit>();
        try {
            if (!words.isEmpty()) collect(hits, entries, words, text.scoped(ids, words, candidates), Method.KEYWORD, threshold);
        } catch (RuntimeException e) {
            log.warn("Scoped keyword retrieval failed ({})", e.getClass().getSimpleName());
        }
        if (vectors != null) {
            try {
                String filter = "document_id in [" + ids.stream().map(String::valueOf).collect(Collectors.joining(",")) + "]";
                var request = SearchRequest.builder().query(question).filterExpression(filter)
                        .similarityThreshold(threshold).topK(candidates).build();
                collect(hits, entries, words, vectors.similaritySearch(request), Method.SEMANTIC, threshold);
            } catch (RuntimeException e) {
                log.warn("Scoped semantic retrieval failed ({})", e.getClass().getSimpleName());
            }
        }
        return hits.values().stream().sorted(Comparator.comparingDouble(Hit::rank).reversed()).limit(limit).toList();
    }

    /** Verify membership even if a vector backend ignores the metadata predicate. */
    private static void collect(Map<String,Hit> hits, Map<Long,CatalogEntry> entries, List<String> words,
                                List<Document> candidates, Method method, double threshold) {
        if (candidates == null) return;
        int index = 0;
        for (var doc : candidates) {
            if (doc.getText() == null || doc.getText().isBlank()) continue;
            CatalogEntry entry;
            try {
                entry = entries.get(Long.valueOf(String.valueOf(doc.getMetadata().get("document_id"))));
            } catch (NumberFormatException ignored) {
                continue;
            }
            if (entry == null) continue;
            Double score = method == Method.SEMANTIC ? doc.getScore() : null;
            if (method == Method.SEMANTIC && (score == null || !Double.isFinite(score) || score < threshold || score > 1)) continue;
            String content = RagLookup.fold(doc.getText());
            double coverage = words.stream().filter(content::contains).count() / (double)Math.max(1, words.size());
            double rank = 1.0 / (RANK_OFFSET + index++);
            if (score != null) {
                // A score at the configured floor contributes rank only. An exact semantic match
                // can compete with full keyword coverage even when the wording differs completely.
                double relevance = threshold >= 1 ? 1 : (score - threshold) / (1 - threshold);
                rank += RELEVANCE_WEIGHT * relevance;
            }
            Hit previous = hits.get(doc.getId());
            var methods = EnumSet.of(method);
            if (previous != null) {
                methods.addAll(previous.methods());
                rank += previous.rank();
            } else {
                rank += RELEVANCE_WEIGHT * coverage;
            }
            hits.put(doc.getId(), new Hit(doc, entry, methods, score, rank));
        }
    }
}
