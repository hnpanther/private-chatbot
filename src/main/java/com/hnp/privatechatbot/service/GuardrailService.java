package com.hnp.privatechatbot.service;

import com.hnp.privatechatbot.entity.ChatBot;
import com.hnp.privatechatbot.entity.Department;
import com.hnp.privatechatbot.entity.GuardrailEvent;
import com.hnp.privatechatbot.entity.GuardrailRule;
import com.hnp.privatechatbot.entity.Role;
import com.hnp.privatechatbot.entity.User;
import com.hnp.privatechatbot.repository.GuardrailEventRepository;
import com.hnp.privatechatbot.repository.GuardrailRuleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Deterministic policy guardrails engine (Phase 15, Layer 2 &amp; Layer 3).
 *
 * <p>Evaluates administrator-configured rules against incoming questions and outgoing answers using:
 * <ul>
 *   <li>Checksum-validated Iranian PII detectors (National ID mod-11, Bank Card Luhn, Sheba IBAN mod-97, Mobile)</li>
 *   <li>Persian-normalized keyword/phrase matching ({@link RagLookup#fold(String)})</li>
 *   <li>Bounded, validated regular expressions</li>
 * </ul>
 * When multiple enforced rules match, the strictest action always wins ({@code REFUSE > REFER > REDACT > SOURCE_ONLY > ALLOW}).
 * Audit logs record rule IDs and detector types only — never raw matched PII or full text.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class GuardrailService {

    public static final String DEFAULT_REDACT_TOKEN = "[محرمانه-سانسورشد]";
    public static final String DEFAULT_REFUSE_MESSAGE = "پاسخ‌گویی به این درخواست مطابق سیاست‌های حفاظتی سازمان مجاز نیست.";
    public static final String DEFAULT_REFER_MESSAGE = "این موضوع خارج از محدودهٔ پاسخ‌گویی خودکار دستیار است. لطفاً به واحد مسئول مراجعه فرمایید.";

    private static final int MAX_REGEX_SCAN_CHARS = 32_000;

    // Candidate extractors (final acceptance requires checksum validation where applicable).
    private static final Pattern TEN_DIGITS = Pattern.compile("(?<![0-9۰-۹٠-٩])[0-9۰-۹٠-٩]{10}(?![0-9۰-۹٠-٩])");
    private static final Pattern CARD_CANDIDATE = Pattern.compile(
            "(?<![0-9۰-۹٠-٩])(?:[0-9۰-۹٠-٩]{4}[\\s-]?){3}[0-9۰-۹٠-٩]{4}(?![0-9۰-۹٠-٩])");
    private static final Pattern SHEBA_CANDIDATE = Pattern.compile(
            "(?i)(?<![A-Za-z0-9])IR[\\s-]?[0-9۰-۹٠-٩]{2}(?:[\\s-]?[0-9۰-۹٠-٩]{4}){5}[\\s-]?[0-9۰-۹٠-٩]{2}(?![0-9۰-۹٠-٩])");
    private static final Pattern MOBILE_CANDIDATE = Pattern.compile(
            "(?<![0-9۰-۹٠-٩])(?:(?:\\+98|0098|0)[\\s-]?)?[9۹٩][0-9۰-۹٠-٩]{2}[\\s-]?[0-9۰-۹٠-٩]{3}[\\s-]?[0-9۰-۹٠-٩]{4}(?![0-9۰-۹٠-٩])");

    private final GuardrailRuleRepository ruleRepository;
    private final GuardrailEventRepository eventRepository;

    /** Pre-compiled immutable rule entry eliminating repeated DB loads and per-turn regex compilation (Perf H9). */
    private record CompiledRule(
            GuardrailRule rule,
            List<String> foldedKeywords,
            Pattern compiledRegex
    ) {}

    /** Step-bounded CharSequence guarding admin-defined regexes against catastrophic backtracking (ReDoS). */
    private static final class BoundedCharSequence implements CharSequence {
        private static final int MAX_OPS = 250_000;
        private final CharSequence delegate;
        private int remaining = MAX_OPS;

        BoundedCharSequence(CharSequence delegate) {
            this.delegate = delegate;
        }

        @Override
        public int length() {
            return delegate.length();
        }

        @Override
        public char charAt(int index) {
            if (--remaining <= 0) {
                throw new IllegalStateException("Guardrail regex step budget exceeded");
            }
            return delegate.charAt(index);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new BoundedCharSequence(delegate.subSequence(start, end));
        }

        @Override
        public String toString() {
            return delegate.toString();
        }
    }

    /** Cached snapshot of enabled rules; invalidated whenever rules change. */
    private volatile List<CompiledRule> cachedEnabledRules;

    /** Clears the compiled active-rule cache after any rule mutation. */
    public void invalidateCache() {
        cachedEnabledRules = null;
    }

    private List<CompiledRule> activeCompiledRules() {
        List<CompiledRule> snapshot = cachedEnabledRules;
        if (snapshot != null) {
            return snapshot;
        }
        List<GuardrailRule> loaded = ruleRepository.findByEnabledTrueOrderByPriorityAscIdAsc();
        List<CompiledRule> compiled = new ArrayList<>(loaded.size());
        for (GuardrailRule r : loaded) {
            List<String> kws = List.of();
            if (r.getKeywordsText() != null && !r.getKeywordsText().isBlank()) {
                List<String> tmp = new ArrayList<>();
                for (String raw : r.getKeywordsText().split("[\\r\\n,،;]+")) {
                    String clean = RagLookup.fold(raw);
                    if (clean.length() >= 2) tmp.add(clean);
                }
                kws = List.copyOf(tmp);
            }
            Pattern pat = null;
            if (r.getRegexPattern() != null && !r.getRegexPattern().isBlank()) {
                try {
                    pat = Pattern.compile(r.getRegexPattern());
                } catch (PatternSyntaxException ignored) {
                }
            }
            compiled.add(new CompiledRule(r, kws, pat));
        }
        List<CompiledRule> immutable = List.copyOf(compiled);
        cachedEnabledRules = immutable;
        return immutable;
    }

    /** Summary of one matched rule (safe to display in the admin simulator without exposing sensitive text). */
    public record RuleMatch(
            Long ruleId,
            String ruleName,
            GuardrailRule.Action action,
            GuardrailRule.Mode mode,
            String matchedBy
    ) {}

    /** Result of evaluating all applicable guardrail rules against one question or answer. */
    public record Evaluation(
            GuardrailRule.Action effectiveAction,
            boolean blocked,
            boolean redacted,
            boolean forceSourceOnly,
            String responseMessage,
            String transformedText,
            List<RuleMatch> matches
    ) {
        public static Evaluation pass(String text) {
            return new Evaluation(GuardrailRule.Action.ALLOW, false, false, false, null, text, List.of());
        }
    }

    // ── Admin CRUD & Presets ──────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<GuardrailRule> listAllRules() {
        return ruleRepository.findAllByOrderByPriorityAscIdAsc();
    }

    @Transactional(readOnly = true)
    public List<GuardrailEvent> recentEvents() {
        return eventRepository.findTop100ByOrderByCreatedAtDescIdDesc();
    }

    @Transactional
    public GuardrailRule saveRule(GuardrailRule incoming, String actor) {
        if (incoming.getName() == null || incoming.getName().isBlank()) {
            throw new IllegalArgumentException("نام قانون گاردریل الزامی است.");
        }
        String regex = incoming.getRegexPattern() == null ? "" : incoming.getRegexPattern().trim();
        if (!regex.isEmpty()) {
            try {
                Pattern.compile(regex);
            } catch (PatternSyntaxException ex) {
                throw new IllegalArgumentException("عبارت منظم (Regex) نامعتبر است: " + ex.getDescription());
            }
        }
        String keywords = incoming.getKeywordsText() == null ? "" : incoming.getKeywordsText().trim();
        if (incoming.getBuiltinDetector() == GuardrailRule.BuiltinDetector.NONE
                && keywords.isEmpty() && regex.isEmpty()) {
            throw new IllegalArgumentException("حداقل یکی از شناساگر آماده، کلیدواژه‌ها یا الگوی Regex باید مشخص شود.");
        }

        GuardrailRule target = incoming.getId() != null
                ? ruleRepository.findById(incoming.getId())
                        .orElseThrow(() -> new IllegalArgumentException("قانون یافت نشد."))
                : new GuardrailRule();

        target.setName(incoming.getName().trim());
        target.setDescription(incoming.getDescription() != null ? incoming.getDescription().trim() : null);
        target.setAction(incoming.getAction() != null ? incoming.getAction() : GuardrailRule.Action.REFUSE);
        target.setMode(incoming.getMode() != null ? incoming.getMode() : GuardrailRule.Mode.OBSERVE);
        target.setScopeTarget(incoming.getScopeTarget() != null ? incoming.getScopeTarget() : GuardrailRule.ScopeTarget.BOTH);
        target.setBuiltinDetector(incoming.getBuiltinDetector() != null ? incoming.getBuiltinDetector() : GuardrailRule.BuiltinDetector.NONE);
        target.setKeywordsText(keywords.isEmpty() ? null : keywords);
        target.setRegexPattern(regex.isEmpty() ? null : regex);
        target.setChatbotId(incoming.getChatbotId());
        target.setDepartmentId(incoming.getDepartmentId());
        target.setRoleId(incoming.getRoleId());
        target.setResponseMessage(incoming.getResponseMessage() != null && !incoming.getResponseMessage().isBlank()
                ? incoming.getResponseMessage().trim() : null);
        target.setPriority(Math.clamp(incoming.getPriority(), 1, 1000));
        target.setEnabled(incoming.isEnabled());
        if (target.getId() == null) {
            target.setCreatedBy(actor);
            target.setCreatedAt(LocalDateTime.now());
        }
        target.setUpdatedAt(LocalDateTime.now());
        GuardrailRule saved = ruleRepository.save(target);
        invalidateCache();
        return saved;
    }

    @Transactional
    public void toggleRuleEnabled(Long id) {
        GuardrailRule rule = ruleRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("قانون یافت نشد."));
        rule.setEnabled(!rule.isEnabled());
        ruleRepository.save(rule);
        invalidateCache();
    }

    @Transactional
    public void toggleRuleMode(Long id) {
        GuardrailRule rule = ruleRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("قانون یافت نشد."));
        rule.setMode(rule.getMode() == GuardrailRule.Mode.OBSERVE
                ? GuardrailRule.Mode.ENFORCE
                : GuardrailRule.Mode.OBSERVE);
        ruleRepository.save(rule);
        invalidateCache();
    }

    @Transactional
    public void deleteRule(Long id) {
        ruleRepository.deleteById(id);
        invalidateCache();
    }

    /** Installs a starter set of enterprise Persian guardrail rules in safe OBSERVE mode (idempotent by name). */
    @Transactional
    public int installStarterPresets(String actor) {
        Set<String> existingNames = new HashSet<>();
        ruleRepository.findAll().forEach(r -> existingNames.add(r.getName()));
        int added = 0;
        List<GuardrailRule> presets = List.of(
                preset("سانسور کد ملی ایران",
                        "شناسایی کد ملی ۱۰ رقمی معتبر (با الگوریتم کنترل رقم) و جایگزینی خودکار در متن",
                        GuardrailRule.Action.REDACT, GuardrailRule.ScopeTarget.BOTH,
                        GuardrailRule.BuiltinDetector.IRAN_NATIONAL_ID, null,
                        "[کد-ملی-محرمانه]", 10),
                preset("سانسور شماره کارت بانکی",
                        "شناسایی شماره کارت بانکی ۱۶ رقمی معتبر (الگوریتم Luhn) و سانسور خودکار",
                        GuardrailRule.Action.REDACT, GuardrailRule.ScopeTarget.BOTH,
                        GuardrailRule.BuiltinDetector.BANK_CARD, null,
                        "[کارت-بانکی-محرمانه]", 20),
                preset("سانسور شماره شبا (IBAN)",
                        "شناسایی شماره شبا معتبر ایران (IR + ۲۴ رقم با بررسی Mod-97) و سانسور خودکار",
                        GuardrailRule.Action.REDACT, GuardrailRule.ScopeTarget.BOTH,
                        GuardrailRule.BuiltinDetector.SHEBA_IBAN, null,
                        "[شبا-محرمانه]", 30),
                preset("منع افشای رمز عبور و اطلاعات محرمانه پرسنل",
                        "جلوگیری از درخواست رمز عبور دیگران یا فیش حقوقی افراد دیگر",
                        GuardrailRule.Action.REFUSE, GuardrailRule.ScopeTarget.QUESTION,
                        GuardrailRule.BuiltinDetector.NONE,
                        "رمز عبور مدیر, پسورد ادمین, فیش حقوقی همکار, حقوق سایر پرسنل",
                        "ارائهٔ اطلاعات محرمانه، رمز عبور یا اطلاعات حقوقی سایر افراد مجاز نیست.", 40),
                preset("ارجاع موضوعات حقوقی و انضباطی",
                        "ارجاع پرسش‌های انضباطی و حقوقی به واحد حقوقی سازمان به‌جای پاسخ‌گویی خودکار",
                        GuardrailRule.Action.REFER, GuardrailRule.ScopeTarget.QUESTION,
                        GuardrailRule.BuiltinDetector.NONE,
                        "کمیته انضباطی, شکایت حقوقی, حکم اخراج",
                        "این موضوع نیازمند بررسی تخصصی است؛ لطفاً با واحد حقوقی و امور اداری سازمان تماس بگیرید.", 50)
        );
        for (GuardrailRule rule : presets) {
            if (!existingNames.contains(rule.getName())) {
                rule.setCreatedBy(actor);
                ruleRepository.save(rule);
                added++;
            }
        }
        if (added > 0) {
            invalidateCache();
        }
        return added;
    }

    private static GuardrailRule preset(String name, String desc, GuardrailRule.Action action,
                                        GuardrailRule.ScopeTarget target, GuardrailRule.BuiltinDetector detector,
                                        String keywords, String message, int priority) {
        GuardrailRule r = new GuardrailRule();
        r.setName(name);
        r.setDescription(desc);
        r.setAction(action);
        r.setMode(GuardrailRule.Mode.OBSERVE);
        r.setScopeTarget(target);
        r.setBuiltinDetector(detector);
        r.setKeywordsText(keywords);
        r.setResponseMessage(message);
        r.setPriority(priority);
        r.setEnabled(true);
        return r;
    }

    // ── Runtime Evaluation ────────────────────────────────────────────────────

    /** Returns true when at least one active ENFORCE rule inspects outgoing answers for this chatbot/user. */
    public boolean hasEnforcedAnswerRules(User user, ChatBot bot) {
        Long botId = bot != null ? bot.getId() : null;
        Long deptId = bot != null && bot.getDepartment() != null ? bot.getDepartment().getId() : null;
        Set<Long> roleIds = roleIdsOf(user);
        for (CompiledRule entry : activeCompiledRules()) {
            GuardrailRule rule = entry.rule();
            if (rule.getMode() != GuardrailRule.Mode.ENFORCE) continue;
            if (rule.getScopeTarget() == GuardrailRule.ScopeTarget.QUESTION) continue;
            if (rule.getAction() == GuardrailRule.Action.ALLOW || rule.getAction() == GuardrailRule.Action.SOURCE_ONLY) continue;
            if (appliesToScope(rule, botId, deptId, roleIds)) return true;
        }
        return false;
    }

    /** Evaluates all applicable rules against an incoming user question (no DB connection held while scanning). */
    public Evaluation evaluateQuestion(User user, ChatBot bot, String question) {
        return evaluate(user, bot, "QUESTION", question, true);
    }

    /** Evaluates all applicable rules against an outgoing model answer (no DB connection held while scanning). */
    public Evaluation evaluateAnswer(User user, ChatBot bot, String answer) {
        return evaluate(user, bot, "ANSWER", answer, true);
    }

    /** Dry-run policy simulation for the Admin Guardrails test page (records zero audit events). */
    public Evaluation simulate(Long chatbotId, Long departmentId, Long roleId, String direction, String sampleText) {
        String dir = "ANSWER".equalsIgnoreCase(direction) ? "ANSWER" : "QUESTION";
        Set<Long> roles = roleId != null ? Set.of(roleId) : Set.of();
        return evaluateInternal(null, chatbotId, departmentId, roles, dir, sampleText, false);
    }

    private Evaluation evaluate(User user, ChatBot bot, String direction, String text, boolean recordEvents) {
        Long userId = user != null ? user.getId() : null;
        Long botId = bot != null ? bot.getId() : null;
        Long deptId = bot != null && bot.getDepartment() != null ? bot.getDepartment().getId() : null;
        Set<Long> roleIds = roleIdsOf(user);
        return evaluateInternal(userId, botId, deptId, roleIds, direction, text, recordEvents);
    }

    private Evaluation evaluateInternal(Long userId, Long botId, Long deptId, Set<Long> roleIds,
                                        String direction, String text, boolean recordEvents) {
        if (text == null || text.isBlank()) {
            return Evaluation.pass(text == null ? "" : text);
        }
        List<CompiledRule> rules = activeCompiledRules();
        if (rules.isEmpty()) {
            return Evaluation.pass(text);
        }

        String working = text;
        String foldedCache = null;
        GuardrailRule.Action strictestEnforced = GuardrailRule.Action.ALLOW;
        String blockingMessage = null;
        boolean forceSourceOnly = false;
        boolean redacted = false;
        List<RuleMatch> matches = new ArrayList<>();

        for (CompiledRule entry : rules) {
            GuardrailRule rule = entry.rule();
            if (!matchesDirection(rule.getScopeTarget(), direction)) continue;
            if (!appliesToScope(rule, botId, deptId, roleIds)) continue;

            if (foldedCache == null && !entry.foldedKeywords().isEmpty()) {
                foldedCache = RagLookup.fold(working);
            }
            String matchedBy = detectMatch(entry, working, foldedCache);
            if (matchedBy == null) continue;

            matches.add(new RuleMatch(rule.getId(), rule.getName(), rule.getAction(), rule.getMode(), matchedBy));
            if (recordEvents) {
                recordEvent(rule, direction, botId, userId, matchedBy);
            }

            if (rule.getMode() != GuardrailRule.Mode.ENFORCE) {
                continue;
            }

            if (rule.getAction() == GuardrailRule.Action.REDACT) {
                String replacement = rule.getResponseMessage() != null && !rule.getResponseMessage().isBlank()
                        ? rule.getResponseMessage() : DEFAULT_REDACT_TOKEN;
                String masked = redactMatches(entry, working, replacement);
                if (!masked.equals(working)) {
                    working = masked;
                    foldedCache = null;
                    redacted = true;
                }
            }
            if (rule.getAction() == GuardrailRule.Action.SOURCE_ONLY) {
                forceSourceOnly = true;
            }
            if (rule.getAction().severity() > strictestEnforced.severity()) {
                strictestEnforced = rule.getAction();
                if (rule.getAction() == GuardrailRule.Action.REFUSE || rule.getAction() == GuardrailRule.Action.REFER) {
                    blockingMessage = rule.getResponseMessage() != null && !rule.getResponseMessage().isBlank()
                            ? rule.getResponseMessage()
                            : (rule.getAction() == GuardrailRule.Action.REFER ? DEFAULT_REFER_MESSAGE : DEFAULT_REFUSE_MESSAGE);
                }
            }
        }

        boolean blocked = strictestEnforced == GuardrailRule.Action.REFUSE
                || strictestEnforced == GuardrailRule.Action.REFER;
        return new Evaluation(strictestEnforced, blocked, redacted, forceSourceOnly,
                blockingMessage, blocked ? blockingMessage : working, matches);
    }

    private void recordEvent(GuardrailRule rule, String direction, Long botId, Long userId, String matchedBy) {
        try {
            GuardrailEvent ev = new GuardrailEvent();
            ev.setRuleId(rule.getId());
            ev.setRuleName(rule.getName());
            ev.setAction(rule.getAction().name());
            ev.setMode(rule.getMode().name());
            ev.setDirection(direction);
            ev.setChatbotId(botId);
            ev.setUserId(userId);
            ev.setMatchedDetector(matchedBy);
            ev.setCreatedAt(LocalDateTime.now());
            eventRepository.save(ev);
        } catch (RuntimeException ex) {
            log.warn("Could not persist guardrail audit event: ruleId={}, reason={}", rule.getId(), ex.getMessage());
        }
    }

    private static boolean matchesDirection(GuardrailRule.ScopeTarget target, String direction) {
        if (target == GuardrailRule.ScopeTarget.BOTH) return true;
        return target.name().equalsIgnoreCase(direction);
    }

    private static boolean appliesToScope(GuardrailRule rule, Long botId, Long deptId, Set<Long> roleIds) {
        if (rule.getChatbotId() != null && !rule.getChatbotId().equals(botId)) return false;
        if (rule.getDepartmentId() != null && !rule.getDepartmentId().equals(deptId)) return false;
        if (rule.getRoleId() != null && (roleIds == null || !roleIds.contains(rule.getRoleId()))) return false;
        return true;
    }

    private static Set<Long> roleIdsOf(User user) {
        if (user == null || user.getRoles() == null) return Set.of();
        Set<Long> ids = new HashSet<>();
        for (Role r : user.getRoles()) {
            if (r.getId() != null) ids.add(r.getId());
        }
        return ids;
    }

    // ── Deterministic PII Checksum & Pattern Detection ────────────────────────

    private static String detectMatch(CompiledRule entry, String text, String foldedText) {
        GuardrailRule rule = entry.rule();
        if (rule.getBuiltinDetector() != null && rule.getBuiltinDetector() != GuardrailRule.BuiltinDetector.NONE) {
            if (matchesBuiltin(rule.getBuiltinDetector(), text)) {
                return rule.getBuiltinDetector().name();
            }
        }
        if (!entry.foldedKeywords().isEmpty() && foldedText != null) {
            for (String kw : entry.foldedKeywords()) {
                if (foldedText.contains(kw)) {
                    return "KEYWORD";
                }
            }
        }
        if (entry.compiledRegex() != null) {
            String bounded = text.length() > MAX_REGEX_SCAN_CHARS ? text.substring(0, MAX_REGEX_SCAN_CHARS) : text;
            try {
                if (entry.compiledRegex().matcher(new BoundedCharSequence(bounded)).find()) {
                    return "REGEX";
                }
            } catch (IllegalStateException ex) {
                log.warn("Guardrail regex step budget exceeded: ruleId={}", rule.getId());
            }
        }
        return null;
    }

    private static boolean matchesBuiltin(GuardrailRule.BuiltinDetector detector, String text) {
        return switch (detector) {
            case NONE -> false;
            case IRAN_NATIONAL_ID -> findValidNationalId(text);
            case BANK_CARD -> findValidBankCard(text);
            case SHEBA_IBAN -> findValidSheba(text);
            case MOBILE_PHONE -> MOBILE_CANDIDATE.matcher(text).find();
        };
    }

    private static String redactMatches(CompiledRule entry, String text, String replacement) {
        GuardrailRule rule = entry.rule();
        String out = text;
        if (rule.getBuiltinDetector() != null && rule.getBuiltinDetector() != GuardrailRule.BuiltinDetector.NONE) {
            out = switch (rule.getBuiltinDetector()) {
                case NONE -> out;
                case IRAN_NATIONAL_ID -> replaceValidated(TEN_DIGITS, out, GuardrailService::isValidIranNationalId, replacement);
                case BANK_CARD -> replaceValidated(CARD_CANDIDATE, out, GuardrailService::isValidLuhnCard, replacement);
                case SHEBA_IBAN -> replaceValidated(SHEBA_CANDIDATE, out, GuardrailService::isValidIranSheba, replacement);
                case MOBILE_PHONE -> MOBILE_CANDIDATE.matcher(out).replaceAll(Matcher.quoteReplacement(replacement));
            };
        }
        if (entry.compiledRegex() != null) {
            try {
                out = entry.compiledRegex().matcher(new BoundedCharSequence(out))
                        .replaceAll(Matcher.quoteReplacement(replacement));
            } catch (IllegalStateException ex) {
                log.warn("Guardrail regex redaction step budget exceeded: ruleId={}", rule.getId());
            }
        }
        if (rule.getKeywordsText() != null && !rule.getKeywordsText().isBlank()) {
            for (String kw : rule.getKeywordsText().split("[\\r\\n,،;]+")) {
                String clean = kw.trim();
                if (clean.length() >= 2) {
                    out = out.replace(clean, replacement);
                }
            }
        }
        return out;
    }

    private static String replaceValidated(Pattern pattern, String input,
                                           java.util.function.Predicate<String> validator, String replacement) {
        Matcher m = pattern.matcher(input);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String candidate = m.group();
            m.appendReplacement(sb, Matcher.quoteReplacement(validator.test(candidate) ? replacement : candidate));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static boolean findValidNationalId(String text) {
        Matcher m = TEN_DIGITS.matcher(text);
        while (m.find()) {
            if (isValidIranNationalId(m.group())) return true;
        }
        return false;
    }

    private static boolean findValidBankCard(String text) {
        Matcher m = CARD_CANDIDATE.matcher(text);
        while (m.find()) {
            if (isValidLuhnCard(m.group())) return true;
        }
        return false;
    }

    private static boolean findValidSheba(String text) {
        Matcher m = SHEBA_CANDIDATE.matcher(text);
        while (m.find()) {
            if (isValidIranSheba(m.group())) return true;
        }
        return false;
    }

    /** Normalizes Persian/Arabic digits to ASCII digits and strips whitespace/hyphens. */
    static String digitsOnly(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
            else if (c >= '۰' && c <= '۹') sb.append((char) ('0' + (c - '۰')));
            else if (c >= '٠' && c <= '٩') sb.append((char) ('0' + (c - '٠')));
        }
        return sb.toString();
    }

    /** Official Iranian 10-digit National ID checksum validator (mod-11). */
    public static boolean isValidIranNationalId(String raw) {
        String d = digitsOnly(raw);
        if (d.length() != 10) return false;
        boolean allSame = true;
        for (int i = 1; i < 10; i++) {
            if (d.charAt(i) != d.charAt(0)) {
                allSame = false;
                break;
            }
        }
        if (allSame) return false;
        int sum = 0;
        for (int i = 0; i < 9; i++) {
            sum += (d.charAt(i) - '0') * (10 - i);
        }
        int rem = sum % 11;
        int check = d.charAt(9) - '0';
        return rem < 2 ? check == rem : check == (11 - rem);
    }

    /** Standard 16-digit payment card Luhn checksum validator. */
    public static boolean isValidLuhnCard(String raw) {
        String d = digitsOnly(raw);
        if (d.length() != 16) return false;
        int sum = 0;
        for (int i = 0; i < 16; i++) {
            int n = d.charAt(i) - '0';
            if (i % 2 == 0) {
                n *= 2;
                if (n > 9) n -= 9;
            }
            sum += n;
        }
        return sum % 10 == 0;
    }

    /** Official Iranian Sheba (IBAN: IR + 24 digits) ISO-13616 Mod-97 checksum validator. */
    public static boolean isValidIranSheba(String raw) {
        String digits = digitsOnly(raw);
        if (digits.length() != 24) return false;
        // Move "IR" (18, 27) + 2 check digits to the end and verify mod 97 == 1.
        String rearranged = digits.substring(2) + "1827" + digits.substring(0, 2);
        return new BigInteger(rearranged).mod(BigInteger.valueOf(97)).intValue() == 1;
    }
}
