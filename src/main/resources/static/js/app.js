/**
 * Private Chatbot — Shared Offline UI Utilities
 *
 * All features in this file run 100% locally in the browser without external libraries:
 *   1. Light / Dark theme persistence and Bootstrap 5.3 [data-bs-theme] synchronization
 *   2. Offline clipboard helper (supports both navigator.clipboard and HTTP LAN fallback)
 *   3. Safe XSS-protected Markdown + <think> reasoning + code block renderer for AI replies
 *   4. Instant client-side search filter for Admin tables
 */
(function () {
    'use strict';

    const THEME_STORAGE_KEY = 'pcb-theme';

    // ── 1. Theme Management ──────────────────────────────────────────────────

    /**
     * Resolves the preferred theme ('light' or 'dark') from localStorage or OS media query.
     */
    function getPreferredTheme() {
        const saved = localStorage.getItem(THEME_STORAGE_KEY);
        if (saved === 'dark' || saved === 'light') {
            return saved;
        }
        return window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches
            ? 'dark'
            : 'light';
    }

    /**
     * Applies the chosen theme to the root <html> element and updates all toggle icons.
     */
    function applyTheme(theme) {
        document.documentElement.setAttribute('data-bs-theme', theme);
        document.querySelectorAll('[data-theme-toggle-icon]').forEach((icon) => {
            icon.className = theme === 'dark' ? 'bi bi-sun-fill' : 'bi bi-moon-stars';
        });
    }

    /**
     * Toggles between light and dark mode and persists the user's choice.
     */
    function toggleTheme() {
        const current = document.documentElement.getAttribute('data-bs-theme') || 'light';
        const next = current === 'dark' ? 'light' : 'dark';
        localStorage.setItem(THEME_STORAGE_KEY, next);
        applyTheme(next);
    }

    // Apply immediately when script loads to keep icons synced
    applyTheme(getPreferredTheme());

    // ── 2. Offline-Safe Clipboard Helper ─────────────────────────────────────

    /**
     * Copies plain text to the clipboard. Falls back to an off-screen textarea
     * when running over plain HTTP on internal air-gapped LAN addresses.
     */
    async function copyToClipboard(text) {
        if (navigator.clipboard && window.isSecureContext) {
            await navigator.clipboard.writeText(text);
            return true;
        }
        const ta = document.createElement('textarea');
        ta.value = text;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.focus();
        ta.select();
        try {
            return document.execCommand('copy');
        } finally {
            document.body.removeChild(ta);
        }
    }

    // ── 3. Safe Offline Markdown & Reasoning Renderer ────────────────────────

    /**
     * Escapes raw HTML characters to guarantee XSS safety before applying Markdown rules.
     */
    function escapeHtml(raw) {
        if (!raw) return '';
        return String(raw)
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;')
            .replace(/'/g, '&#39;');
    }

    /**
     * Formats inline Markdown tokens (inline code, bold, italic) on already-escaped text.
     */
    function formatInlineMarkdown(escapedLine) {
        // Protect inline code spans first so bold/italic regexes do not touch code contents
        const codeSpans = [];
        let processed = escapedLine.replace(/`([^`]+)`/g, (_, code) => {
            const idx = codeSpans.length;
            codeSpans.push(`<code class="inline-code">${code}</code>`);
            return `@@INLINECODE_${idx}@@`;
        });

        // Bold (**text**) and Italic (*text*)
        processed = processed
            .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
            .replace(/(^|[^*])\*([^*\n]+)\*(?!\*)/g, '$1<em>$2</em>');

        // Restore protected inline code spans
        return processed.replace(/@@INLINECODE_(\d+)@@/g, (_, idx) => codeSpans[Number(idx)]);
    }

    /**
     * Converts raw LLM text (including optional <think>...</think> blocks and fenced code blocks)
     * into safe, readable HTML without any external runtime dependencies.
     */
    function renderMarkdown(rawText) {
        if (!rawText) return '';

        let working = String(rawText).replace(/\r\n/g, '\n');

        // Step A: Extract <think>...</think> reasoning blocks (used by DeepSeek-R1, QwQ, etc.)
        const thinkBlocks = [];
        working = working.replace(/<think>([\s\S]*?)<\/think>/gi, (_, thought) => {
            const cleanThought = thought.trim();
            if (!cleanThought) return '';
            const idx = thinkBlocks.length;
            thinkBlocks.push(
                `<details class="ai-think-box">` +
                    `<summary><i class="bi bi-lightbulb me-1"></i> فرآیند استدلال مدل</summary>` +
                    `<div class="ai-think-content">${escapeHtml(cleanThought)}</div>` +
                `</details>`
            );
            return `\n@@THINKBLOCK_${idx}@@\n`;
        });

        // Step B: Extract fenced code blocks (```lang ... ```) before line-by-line processing
        const codeBlocks = [];
        working = working.replace(/```([a-zA-Z0-9_+-]*)\n?([\s\S]*?)```/g, (_, lang, code) => {
            const idx = codeBlocks.length;
            const label = escapeHtml((lang || 'code').trim());
            const trimmedCode = code.replace(/\n$/, '');
            const encodedRaw = encodeURIComponent(trimmedCode);
            codeBlocks.push(
                `<div class="code-block-wrap">` +
                    `<div class="code-block-header">` +
                        `<span class="font-monospace">${label}</span>` +
                        `<button type="button" class="code-copy-btn" data-raw-code="${encodedRaw}" onclick="window.PcbUI.copyCodeButton(this)">` +
                            `<i class="bi bi-clipboard me-1"></i>کپی` +
                        `</button>` +
                    `</div>` +
                    `<pre><code>${escapeHtml(trimmedCode)}</code></pre>` +
                `</div>`
            );
            return `\n@@CODEBLOCK_${idx}@@\n`;
        });

        // Step C: Escape all remaining text and parse block-level structures
        const lines = working.split('\n');
        const htmlParts = [];
        let listType = null; // 'ul' | 'ol' | null

        const closeList = () => {
            if (listType) {
                htmlParts.push(`</${listType}>`);
                listType = null;
            }
        };

        for (let i = 0; i < lines.length; i++) {
            const rawLine = lines[i];
            const trimmed = rawLine.trim();

            // Restore placeholders directly as block elements
            const thinkMatch = trimmed.match(/^@@THINKBLOCK_(\d+)@@$/);
            if (thinkMatch) {
                closeList();
                htmlParts.push(thinkBlocks[Number(thinkMatch[1])]);
                continue;
            }
            const codeMatch = trimmed.match(/^@@CODEBLOCK_(\d+)@@$/);
            if (codeMatch) {
                closeList();
                htmlParts.push(codeBlocks[Number(codeMatch[1])]);
                continue;
            }

            if (!trimmed) {
                closeList();
                continue;
            }

            const escaped = escapeHtml(rawLine);

            // Headings (# to ####)
            const headingMatch = escaped.match(/^\s*(#{1,4})\s+(.+)$/);
            if (headingMatch) {
                closeList();
                const level = headingMatch[1].length;
                htmlParts.push(`<h${level}>${formatInlineMarkdown(headingMatch[2])}</h${level}>`);
                continue;
            }

            // Horizontal rule
            if (/^\s*(---|\*\*\*)\s*$/.test(escaped)) {
                closeList();
                htmlParts.push('<hr class="my-2">');
                continue;
            }

            // Blockquote (> ...)
            const quoteMatch = escaped.match(/^\s*&gt;\s?(.*)$/);
            if (quoteMatch) {
                closeList();
                htmlParts.push(`<blockquote>${formatInlineMarkdown(quoteMatch[1])}</blockquote>`);
                continue;
            }

            // Unordered list (- or *)
            const ulMatch = escaped.match(/^\s*[-*•]\s+(.+)$/);
            if (ulMatch) {
                if (listType !== 'ul') {
                    closeList();
                    listType = 'ul';
                    htmlParts.push('<ul>');
                }
                htmlParts.push(`<li>${formatInlineMarkdown(ulMatch[1])}</li>`);
                continue;
            }

            // Ordered list (1. or ۱.)
            const olMatch = escaped.match(/^\s*(?:\d+|[۰-۹]+)[.)]\s+(.+)$/);
            if (olMatch) {
                if (listType !== 'ol') {
                    closeList();
                    listType = 'ol';
                    htmlParts.push('<ol>');
                }
                htmlParts.push(`<li>${formatInlineMarkdown(olMatch[1])}</li>`);
                continue;
            }

            // Standard paragraph line
            closeList();
            htmlParts.push(`<p>${formatInlineMarkdown(escaped)}</p>`);
        }

        closeList();
        return htmlParts.join('');
    }

    /**
     * Handles click on a fenced code block's "Copy" button with visual confirmation.
     */
    async function copyCodeButton(btn) {
        const raw = decodeURIComponent(btn.getAttribute('data-raw-code') || '');
        const ok = await copyToClipboard(raw);
        if (ok) {
            const original = btn.innerHTML;
            btn.innerHTML = '<i class="bi bi-check2 me-1"></i>کپی شد';
            setTimeout(() => { btn.innerHTML = original; }, 1800);
        }
    }

    /**
     * Copies the raw content of a full AI message bubble.
     */
    async function copyMessageBubble(btn) {
        const raw = btn.getAttribute('data-raw-msg') || '';
        const ok = await copyToClipboard(raw);
        if (ok) {
            const icon = btn.querySelector('i');
            if (icon) {
                const prev = icon.className;
                icon.className = 'bi bi-check2 text-success';
                setTimeout(() => { icon.className = prev; }, 1800);
            }
        }
    }

    // ── 4. Client-Side Admin Table Search ────────────────────────────────────

    /**
     * Attaches live text filtering to an HTML table body.
     * Rows tagged with [data-empty-row] are ignored during search.
     */
    function bindTableSearch(inputId, tableId) {
        const input = document.getElementById(inputId);
        const table = document.getElementById(tableId);
        if (!input || !table) return;

        input.addEventListener('input', () => {
            const query = input.value.trim().toLowerCase();
            const rows = table.querySelectorAll('tbody tr:not([data-empty-row])');
            rows.forEach((row) => {
                const text = row.textContent.toLowerCase();
                row.style.display = !query || text.includes(query) ? '' : 'none';
            });
        });
    }

    // Bind global theme toggle buttons once DOM is ready
    document.addEventListener('DOMContentLoaded', () => {
        applyTheme(getPreferredTheme());
        document.querySelectorAll('[data-action="toggle-theme"]').forEach((btn) => {
            btn.addEventListener('click', toggleTheme);
        });
    });

    // Expose public helper namespace
    window.PcbUI = {
        toggleTheme,
        copyToClipboard,
        escapeHtml,
        renderMarkdown,
        copyCodeButton,
        copyMessageBubble,
        bindTableSearch
    };
})();
