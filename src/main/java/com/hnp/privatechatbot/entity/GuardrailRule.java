package com.hnp.privatechatbot.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Administrator-defined content and policy guardrail rule (Phase 15, Layer 2).
 *
 * <p>Rules are evaluated deterministically (checksum PII detectors, Persian-normalized keywords,
 * and bounded regex patterns) across incoming user questions, outgoing model answers, or both.
 * When multiple enforced rules match, the strictest action always wins:
 * {@code REFUSE > REFER > REDACT > SOURCE_ONLY > ALLOW}.
 */
@Entity
@Table(name = "guardrail_rules")
@Data
@NoArgsConstructor
public class GuardrailRule {

    /** Policy enforcement action ordered from most permissive to strictest. */
    public enum Action {
        ALLOW(0, "مجاز (عادی)"),
        SOURCE_ONLY(1, "فقط از اسناد"),
        REDACT(2, "سانسور بخش حساس"),
        REFER(3, "ارجاع به واحد مسئول"),
        REFUSE(4, "رد درخواست");

        private final int severity;
        private final String labelFa;

        Action(int severity, String labelFa) {
            this.severity = severity;
            this.labelFa = labelFa;
        }

        public int severity() {
            return severity;
        }

        public String getLabelFa() {
            return labelFa;
        }
    }

    /** Observe logs matches without altering chat; Enforce applies the rule's action. */
    public enum Mode {
        OBSERVE("مشاهده (آزمایشی)"),
        ENFORCE("اعمال فعال");

        private final String labelFa;

        Mode(String labelFa) {
            this.labelFa = labelFa;
        }

        public String getLabelFa() {
            return labelFa;
        }
    }

    /** Which direction of a chat turn this rule inspects. */
    public enum ScopeTarget {
        BOTH("پرسش و پاسخ"),
        QUESTION("فقط پرسش کاربر"),
        ANSWER("فقط پاسخ مدل");

        private final String labelFa;

        ScopeTarget(String labelFa) {
            this.labelFa = labelFa;
        }

        public String getLabelFa() {
            return labelFa;
        }
    }

    /** Built-in offline deterministic detectors with checksum validation where applicable. */
    public enum BuiltinDetector {
        NONE("بدون شناساگر آماده (فقط کلیدواژه/الگو)"),
        IRAN_NATIONAL_ID("کد ملی ایران (۱۰ رقمی با کنترل رقم)"),
        BANK_CARD("شماره کارت بانکی (۱۶ رقمی با Luhn)"),
        SHEBA_IBAN("شماره شبا ایران (IR + ۲۴ رقم با Mod-97)"),
        MOBILE_PHONE("شماره تلفن همراه ایران");

        private final String labelFa;

        BuiltinDetector(String labelFa) {
            this.labelFa = labelFa;
        }

        public String getLabelFa() {
            return labelFa;
        }
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 150)
    private String name;

    @Column(length = 400)
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Action action = Action.REFUSE;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Mode mode = Mode.OBSERVE;

    @Enumerated(EnumType.STRING)
    @Column(name = "scope_target", nullable = false, length = 16)
    private ScopeTarget scopeTarget = ScopeTarget.BOTH;

    /** Optional comma/newline separated keywords or phrases matched after Persian normalization. */
    @Column(name = "keywords_text", columnDefinition = "TEXT")
    private String keywordsText;

    /** Optional bounded regular expression pattern. */
    @Column(name = "regex_pattern", length = 500)
    private String regexPattern;

    @Enumerated(EnumType.STRING)
    @Column(name = "builtin_detector", nullable = false, length = 40)
    private BuiltinDetector builtinDetector = BuiltinDetector.NONE;

    /** Optional chatbot scope (null = applies to all chatbots). */
    @Column(name = "chatbot_id")
    private Long chatbotId;

    /** Optional department scope (null = applies to all departments). */
    @Column(name = "department_id")
    private Long departmentId;

    /** Optional role/group scope (null = applies to all groups). */
    @Column(name = "role_id")
    private Long roleId;

    /** Persian refusal/referral message (or custom replacement text for REDACT). */
    @Column(name = "response_message", length = 600)
    private String responseMessage;

    @Column(nullable = false)
    private int priority = 100;

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(name = "created_by", length = 150)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();

    @PreUpdate
    void preUpdate() {
        this.updatedAt = LocalDateTime.now();
    }
}
