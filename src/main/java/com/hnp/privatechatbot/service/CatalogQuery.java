package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.util.ControlledDocument;
import com.hnp.privatechatbot.entity.ChatMessage;
import com.hnp.privatechatbot.util.TextSearch;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Route inventory operations separately from questions about selected documents. */
record CatalogQuery(Intent intent, String type, List<String> keys, String search) {
    /** LIST and COUNT operate on groups, while QA and COMPARE need source passages. */
    enum Intent { LIST, COUNT, IDENTIFIER, DOCUMENT_QA, COMPARE }
    private static final Pattern TYPE = Pattern.compile(
            "مناقصات|مناقصه|قرارداد|آیین نامه|آیین‌نامه|آییننامه|دستورالعمل|نرم افزار|تجهیزات|(?<![آ-ی])نامه|اسناد|سند|مدارک");
    private static final Pattern COUNT = Pattern.compile("تعداد|چند\\s*(?:تا\\s*)?(?:مناقص|قرارداد|سند|نامه|دستورالعمل|مدرک|آیین|تجهیز)|چندتاست");
    private static final Pattern LIST = Pattern.compile("(?<!چک ?)لیست|فهرست|همه|تمامی|کلیه|نام ببر|چه مناقص|(?:شماره|موضوع) (?:مناقصات|مناقصه ها)|مناقصات رو بده");
    private static final Pattern DETAIL = Pattern.compile(
            "کارفرما|برنده|پیمانکار|مقدار|قیمت|شرکت کننده|مبلغ|مهلت|تاریخ|تضمین|ضمانت|شرایط|مدت|محل|زمان|هزینه|نحوه|جزئیات|مدارک لازم|پرداخت|خلاصه|بند |ماده |الزام|مقایسه|تفاوت|چطور|چگونه|پر کن");
    private static final Pattern SHORT = Pattern.compile(
            "(?<![آ-ی])(?:مناقصه|مناقصات|قرارداد|نامه|سند|آیین نامه|دستورالعمل|تجهیزات)\\s*(?:های?\\s*)?(?:(?:با )?(?:کد|شماره)\\s*)?[:#-]?\\s*(\\d{1,12})(?!\\d)");
    private static final Pattern PAIR = Pattern.compile("(?:و|با|،|,|تا)\\s*(\\d{2,12})(?!\\d)");
    private static final Pattern CODE = Pattern.compile("(?<![a-z0-9])([a-z]{2,12}(?:[-_/][a-z]{1,6}){1,3}[-_/]\\d{1,12}(?:[-_/]\\d{1,3})?|[a-z]{2,12}[-_/]\\d{2,12})(?![a-z0-9])");
    private static final Pattern TOPIC = Pattern.compile("موضوع|عنوان|مربوط به چی|درباره چی|چیه|چیست|برای چیه");

    private static final Pattern REFERENCE = Pattern.compile(
            "تضمینش|ضمانتش|مبلغش|مهلتش|موضوعش|شرایطش|(?:این|همون|همان|اون|آن) (?:مناقصه|قرارداد|سند|نامه)");

    private static final Pattern CODE_REFERENCE = Pattern.compile("(?:این|همون|همان|اون) (?:روش اجرایی|دستورالعمل|فرم|نظام نامه|آیین نامه|مدرک|سند|نامه)"
            + "|(?:^|\\s)(?:آن|اون)(?:\\s|$)|موضوعش|شرایطش|خلاصه.?اش|چک.?لیستش");

    /**
     * Carries the document code of the latest question that named one, so "what did the previous revision say?"
     * stays with the same document. Null when the question does not refer to it.
     */
    private static String resolveCode(String question, List<ChatMessage> history) {
        String q = normalize(question);
        if (!CODE_REFERENCE.matcher(q).find() && !DocumentHistory.of(question).asked()) return null;
        String rest = DocumentHistory.strip(q);
        if (rest.matches(".*\\d.*") || rest.contains("مناقصه") || rest.contains("قرارداد")) return null;
        for (ChatMessage previous : history.reversed()) {
            if (previous.getRole() != ChatMessage.Role.USER || previous.getContent() == null
                    || previous.getContent().equals(question)) continue;
            String content = DocumentHistory.strip(normalize(previous.getContent()));
            var codes = CODE.matcher(content).results().map(m -> m.group(1)).distinct().toList();
            if (codes.size() == 1 && ControlledDocument.isCode(codes.getFirst())) return codes.getFirst() + " " + question;
            // Only a chain of references may reach back further than the previous question.
            if (!codes.isEmpty() || (!CODE_REFERENCE.matcher(content).find()
                    && !DocumentHistory.of(previous.getContent()).asked())) return null;
        }
        return null;
    }

    /** Carry a single explicit identifier across an immediate reference, never an old answer or a list. */
    static String resolveReference(String question, List<ChatMessage> history) {
        if (history == null || history.isEmpty()) return question;
        String coded = resolveCode(question, history);
        if (coded != null) return coded;
        if (!REFERENCE.matcher(question).find()
                || question.matches(".*\\p{Nd}.*") || parse(question) != null) return question;
        for (ChatMessage previous : history.reversed()) {
            if (previous.getRole() != ChatMessage.Role.USER) continue;
            String content = previous.getContent();
            if (content == null || content.equals(question)) continue;
            var prior = parse(content);
            if (prior == null || prior.keys().size() != 1 || prior.type().isBlank()) break;
            String type = CatalogExtractor.TYPES.get(prior.type());
            if (!prior.keys().getFirst().matches("[0-9]+")) break;
            var named = TYPE.matcher(RagLookup.fold(question));
            if (named.find() && !named.group().equals(type)) break;
            return type + " " + prior.keys().getFirst() + " " + question;
        }
        return question;
    }

    /** Fold Persian and Arabic variants without treating arbitrary short numbers as directory IDs. */
    static CatalogQuery parse(String question) {
        return parse(question, Map.of());
    }

    /** @param types names by code. Types added or renamed by the administrator are recognized by these names. */
    static CatalogQuery parse(String question, Map<String, String> types) {
        // A revision number is not a document number. CatalogRetrieval reads it from the question itself.
        String q = DocumentHistory.strip(normalize(question));
        var custom = customType(q, types);
        if (custom != null) q = custom.getValue();
        var te = CatalogExtractor.TE.matcher(q);
        var ids = new LinkedHashSet<String>();
        while (te.find()) ids.add(CatalogExtractor.key(te.group(1)));
        boolean tender = !ids.isEmpty() || q.contains("مناقصه") || q.contains("مناقصات");
        String type = tender ? "TENDER" : custom != null ? custom.getKey() : "";
        if (!tender) {
            // An added type was replaced by the general word, so this loop cannot override it.
            var named = TYPE.matcher(q);
            while (named.find()) {
                String label = named.group().replace("آییننامه", "آیین نامه");
                for (var entry : CatalogExtractor.TYPES.entrySet()) {
                    if (!entry.getKey().equals("OTHER") && label.equals(entry.getValue())) type = entry.getKey();
                }
                if (!type.isBlank()) break;
            }
            var code = CODE.matcher(q);
            while (code.find()) ids.add(CatalogExtractor.key(code.group(1)));
        }
        var numeric = SHORT.matcher(q);
        while (numeric.find()) ids.add(CatalogExtractor.key(numeric.group(1)));
        if (!ids.isEmpty() && (q.contains("مقایسه") || q.contains("تفاوت") || q.contains("فرق"))) {
            var next = PAIR.matcher(q);
            while (next.find()) ids.add(CatalogExtractor.key(next.group(1)));
        }
        boolean detail = DETAIL.matcher(q).find();
        Intent intent;
        if (ids.isEmpty()) {
            if (!TYPE.matcher(q).find() || detail) return null;
            // "List the equipment in the tender" asks for evidence, not the tender inventory.
            if (tender && q.matches(".*(?:لیست|فهرست|تعداد) (?:تجهیزات|مدارک|اسناد|اقلام|شرکت).*")) return null;
            if (COUNT.matcher(q).find()) intent = Intent.COUNT;
            else if (LIST.matcher(q).find()) intent = Intent.LIST;
            else return null;
        } else if (ids.size() > 1) {
            intent = Intent.COMPARE;
        } else {
            String rest = SHORT.matcher(CatalogExtractor.TE.matcher(q).replaceAll(" ")).replaceAll(" ");
            rest = CODE.matcher(rest).replaceAll(" ").replaceAll("[؟?!.]", "").strip();
            intent = !detail && (TOPIC.matcher(q).find() || rest.isEmpty() || rest.equals("مناقصه"))
                    ? Intent.IDENTIFIER : Intent.DOCUMENT_QA;
        }
        String withoutCodes = CODE.matcher(CatalogExtractor.TE.matcher(q).replaceAll(" ")).replaceAll(" ");
        String search = TYPE.matcher(withoutCodes).replaceAll(" ")
                .replaceAll("(تضمین|ضمانت|مبلغ|مهلت|شرایط)ش", "$1")
                .replaceAll("\\bte\\b|\\d+|مقایسه|تفاوت|فرق|مربوط|میشه|چقدره|چقدر", " ");
        return new CatalogQuery(intent, type, List.copyOf(ids), search.strip());
    }

    private static String normalize(String text) {
        return RagLookup.fold(text).replace('\u200C', ' ').replaceAll("\\s+", " ").strip();
    }

    /**
     * Finds an added type in a question that names no built-in type. The name is replaced by the general word
     * for a document, so every rule for lists, counts and numbers also applies to added types.
     *
     * @return the type code and the changed question, or null
     */
    private static Map.Entry<String, String> customType(String q, Map<String, String> types) {
        // A longer name wins, so "technical report" is not read as "report".
        var added = types.entrySet().stream()
                .filter(t -> !TextSearch.compact(t.getValue())
                        .equals(TextSearch.compact(CatalogExtractor.TYPES.getOrDefault(t.getKey(), ""))))
                .sorted(Comparator.comparingInt((Map.Entry<String, String> t) -> t.getValue().length()).reversed())
                .toList();
        for (var type : added) {
            String name = java.util.Arrays.stream(normalize(type.getValue()).split(" "))
                    .map(Pattern::quote).collect(java.util.stream.Collectors.joining("\\s?"));
            var match = Pattern.compile("(?<![\\p{L}\\p{N}])" + name + "(?=(?:\\s?(?:هایی|های|ها))?(?![\\p{L}\\p{N}]))").matcher(q);
            if (!match.find()) continue;
            String general = match.replaceAll("سند");
            var other = TYPE.matcher(general);
            boolean builtIn = CatalogExtractor.TE.matcher(general).find();
            while (!builtIn && other.find()) builtIn = !java.util.Set.of("سند", "اسناد", "مدارک").contains(other.group());
            if (!builtIn) return Map.entry(type.getKey(), general);
        }
        return null;
    }
}
