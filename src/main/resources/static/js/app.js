/**
 * Private Chatbot — Offline Enterprise UI Runtime (Zero External Dependencies)
 *
 * Capabilities:
 *   1. Light / Dark theme state synced across [data-theme] and [data-bs-theme]
 *   2. Accessible modal dialog controller (window.PcbUI.openDialog / closeDialog), dropdowns, and toasts
 *   3. Global Ctrl+K / Cmd+K Quick Switcher across conversations and navigation
 *   4. Offline clipboard helper with LAN HTTP fallback
 *   5. Incremental streaming-safe Markdown renderer supporting:
 *      - Live unclosed <think> reasoning blocks and fenced ``` code blocks during token streaming
 *      - GitHub-Flavored Markdown (GFM) pipe tables, task lists, links and strikethrough
 *      - Local regex-based code syntax highlighting (Java, Python, SQL, JS/TS, JSON, Bash)
 *      - Automatic bidirectional paragraph direction for mixed Persian/English prose
 *   6. Client-side table filtering
 */
(function () {
    'use strict';

    const THEME_STORAGE_KEY = 'pcb-theme';

    // ── 1. Theme Controller ──────────────────────────────────────────────────

    function getPreferredTheme() {
        try {
            const saved = localStorage.getItem(THEME_STORAGE_KEY);
            if (saved === 'dark' || saved === 'light') {
                return saved;
            }
        } catch (e) {}
        return window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches
            ? 'dark'
            : 'light';
    }

    function applyTheme(theme) {
        document.documentElement.setAttribute('data-theme', theme);
        document.documentElement.setAttribute('data-bs-theme', theme);
        document.querySelectorAll('[data-theme-toggle-icon]').forEach((icon) => {
            icon.className = theme === 'dark' ? 'bi bi-sun-fill' : 'bi bi-moon-stars';
        });
    }

    function toggleTheme() {
        const current = document.documentElement.getAttribute('data-theme')
            || document.documentElement.getAttribute('data-bs-theme')
            || 'light';
        const next = current === 'dark' ? 'light' : 'dark';
        try {
            localStorage.setItem(THEME_STORAGE_KEY, next);
        } catch (e) {}
        applyTheme(next);
    }

    applyTheme(getPreferredTheme());

    // ── 2. Dialogs, Dropdowns & Toasts ───────────────────────────────────────

    const dialogTriggers = new WeakMap();
    const dialogControls = 'button:enabled, a[href], input:enabled:not([type="hidden"]), select:enabled, textarea:enabled';

    /** Move focus into the modal and remember the origin for keyboard navigation. */
    function openDialog(dialogId) {
        const backdrop = typeof dialogId === 'string' ? document.getElementById(dialogId) : dialogId;
        if (!backdrop || backdrop.classList.contains('open')) return;
        const previous = document.querySelector('.pcb-dialog-backdrop.open');
        if (previous) closeDialog(previous);
        dialogTriggers.set(backdrop, document.activeElement);
        backdrop.classList.add('open');
        backdrop.setAttribute('aria-hidden', 'false');
        const field = backdrop.querySelector('input:enabled:not([type="hidden"]), select:enabled, textarea:enabled');
        (field || backdrop.querySelector(dialogControls))?.focus();
    }

    /** Copy column titles to the cells. Phones show each row as a card without the table header. */
    function labelTableCells() {
        document.querySelectorAll('.pcb-table').forEach((table) => {
            const titles = Array.from(table.querySelectorAll('thead th'), (th) => th.textContent.trim());
            table.querySelectorAll('tbody tr').forEach((row) => {
                Array.from(row.cells).forEach((cell, index) => {
                    if (cell.colSpan === 1 && titles[index]) cell.dataset.label = titles[index];
                });
            });
        });
    }

    /** Restore focus before hiding the modal from assistive technology. */
    function closeDialog(dialogId) {
        const backdrop = typeof dialogId === 'string' ? document.getElementById(dialogId) : dialogId;
        if (!backdrop) return;
        backdrop.classList.remove('open');
        dialogTriggers.get(backdrop)?.focus();
        dialogTriggers.delete(backdrop);
        backdrop.setAttribute('aria-hidden', 'true');
    }

    function toast(message, type) {
        let stack = document.getElementById('pcbToastStack');
        if (!stack) {
            stack = document.createElement('div');
            stack.id = 'pcbToastStack';
            stack.className = 'toast-stack';
            document.body.appendChild(stack);
        }
        const item = document.createElement('div');
        item.className = 'pcb-toast ' + (type || 'info');
        item.textContent = message;
        stack.appendChild(item);
        setTimeout(() => {
            item.remove();
        }, 3200);
    }

    // ── 2b. Bespoke Offline Persian RTL Confirmation Modal ───────────────────

    let confirmResolver = null;

    function ensureConfirmDialog() {
        let backdrop = document.getElementById('pcbConfirmDialog');
        if (backdrop) return backdrop;

        backdrop = document.createElement('div');
        backdrop.className = 'pcb-dialog-backdrop';
        backdrop.id = 'pcbConfirmDialog';
        backdrop.setAttribute('aria-hidden', 'true');

        const panel = document.createElement('div');
        panel.className = 'pcb-dialog pcb-confirm-dialog';
        panel.setAttribute('role', 'alertdialog');
        panel.setAttribute('aria-modal', 'true');
        panel.setAttribute('aria-labelledby', 'pcbConfirmTitle');
        panel.setAttribute('aria-describedby', 'pcbConfirmMessage');

        const header = document.createElement('div');
        header.className = 'pcb-dialog-header';
        const titleWrap = document.createElement('h2');
        titleWrap.className = 'pcb-dialog-title pcb-confirm-title';
        titleWrap.id = 'pcbConfirmTitle';
        const icon = document.createElement('i');
        icon.className = 'bi bi-exclamation-triangle-fill';
        icon.id = 'pcbConfirmIcon';
        const titleText = document.createElement('span');
        titleText.id = 'pcbConfirmTitleText';
        titleText.textContent = 'تأیید حذف';
        titleWrap.append(icon, titleText);

        const closeBtn = document.createElement('button');
        closeBtn.type = 'button';
        closeBtn.className = 'pcb-btn pcb-btn-icon sm pcb-btn-ghost';
        closeBtn.setAttribute('aria-label', 'بستن');
        closeBtn.innerHTML = '<i class="bi bi-x-lg"></i>';
        header.append(titleWrap, closeBtn);

        const body = document.createElement('div');
        body.className = 'pcb-dialog-body';
        const msg = document.createElement('p');
        msg.className = 'pcb-confirm-message';
        msg.id = 'pcbConfirmMessage';
        body.append(msg);

        const footer = document.createElement('div');
        footer.className = 'pcb-dialog-footer';
        const cancelBtn = document.createElement('button');
        cancelBtn.type = 'button';
        cancelBtn.className = 'pcb-btn';
        cancelBtn.id = 'pcbConfirmCancelBtn';
        cancelBtn.textContent = 'انصراف';
        const okBtn = document.createElement('button');
        okBtn.type = 'button';
        okBtn.className = 'pcb-btn pcb-btn-danger';
        okBtn.id = 'pcbConfirmOkBtn';
        okBtn.textContent = 'بله، حذف شود';
        footer.append(cancelBtn, okBtn);

        panel.append(header, body, footer);
        backdrop.append(panel);
        document.body.append(backdrop);

        const settle = (accepted) => {
            closeDialog(backdrop);
            const resolve = confirmResolver;
            confirmResolver = null;
            if (resolve) resolve(accepted);
        };

        cancelBtn.addEventListener('click', () => settle(false));
        closeBtn.addEventListener('click', () => settle(false));
        okBtn.addEventListener('click', () => settle(true));
        backdrop.addEventListener('click', (e) => { if (e.target === backdrop) settle(false); });
        backdrop.addEventListener('keydown', (e) => {
            if (e.key === 'Escape') {
                e.stopPropagation();
                settle(false);
            }
        });
        return backdrop;
    }

    /**
     * Opens a styled RTL confirmation popup modal and resolves with {@code true} only when confirmed.
     */
    function confirmDialog(message, { title = 'تأیید حذف', confirmLabel = 'بله، حذف شود', danger = true } = {}) {
        const backdrop = ensureConfirmDialog();
        if (confirmResolver) {
            const prev = confirmResolver;
            confirmResolver = null;
            prev(false);
        }
        document.getElementById('pcbConfirmTitleText').textContent = title;
        document.getElementById('pcbConfirmMessage').textContent = message || 'آیا از انجام این عملیات اطمینان دارید؟';
        const okBtn = document.getElementById('pcbConfirmOkBtn');
        okBtn.textContent = confirmLabel;
        okBtn.className = danger ? 'pcb-btn pcb-btn-danger' : 'pcb-btn pcb-btn-primary';
        const icon = document.getElementById('pcbConfirmIcon');
        icon.style.color = danger ? 'var(--danger)' : 'var(--brand)';

        openDialog(backdrop);
        document.getElementById('pcbConfirmCancelBtn')?.focus();
        return new Promise((resolve) => {
            confirmResolver = resolve;
        });
    }

    // ── 3. Offline Clipboard Helper ──────────────────────────────────────────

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

    // ── 4. Offline Code Syntax Highlighter & Streaming Markdown Renderer ─────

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
     * Lightweight offline syntax highlighter operating on HTML-escaped code text.
     */
    function highlightCode(escapedCode, lang) {
        const l = (lang || '').toLowerCase();
        if (!l || l === 'text' || l === 'txt') {
            return escapedCode;
        }

        const tokens = [];
        const stash = (cls, match) => {
            const id = tokens.length;
            tokens.push(`<span class="${cls}">${match}</span>`);
            return `@@HLTOK_${id}@@`;
        };

        let out = escapedCode;

        // 1. Comments & strings first so keywords inside them are never touched
        if (l === 'python' || l === 'py' || l === 'bash' || l === 'sh' || l === 'yaml' || l === 'yml') {
            out = out.replace(/(#[^\n]*)/g, (m) => stash('tok-com', m));
        } else if (l === 'sql') {
            out = out.replace(/(--[^\n]*)/g, (m) => stash('tok-com', m));
        } else {
            out = out.replace(/(\/\/[^\n]*|\/\*[\s\S]*?\*\/)/g, (m) => stash('tok-com', m));
        }

        out = out.replace(/(&quot;(?:\\.|[^&])*?&quot;|&#39;(?:\\.|[^&])*?&#39;)/g, (m) => stash('tok-str', m));

        // 2. Language keywords
        const kwPattern = /\b(public|private|protected|class|interface|record|enum|extends|implements|return|if|else|for|while|switch|case|break|continue|new|try|catch|finally|throw|throws|void|int|long|boolean|double|float|String|var|let|const|function|async|await|import|from|export|default|def|None|True|False|self|SELECT|FROM|WHERE|JOIN|LEFT|RIGHT|INNER|ON|GROUP|BY|ORDER|INSERT|INTO|VALUES|UPDATE|SET|DELETE|CREATE|TABLE|AND|OR|NOT|NULL|AS|LIMIT|true|false|null)\b/g;
        out = out.replace(kwPattern, (m) => stash('tok-kw', m));

        // 3. Numbers
        out = out.replace(/\b(\d+(?:\.\d+)?)\b/g, (m) => stash('tok-num', m));

        return out.replace(/@@HLTOK_(\d+)@@/g, (_, idx) => tokens[Number(idx)]);
    }

    /** Emphasis runs after links are stashed so asterisks inside a URL stay literal. */
    function emphasis(escaped) {
        return escaped
            .replace(/~~([^~\n]+)~~/g, '<del>$1</del>')
            .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
            .replace(/(^|[^*])\*([^*\n]+)\*(?!\*)/g, '$1<em>$2</em>');
    }

    /**
     * Allow only navigable URLs. The value is already HTML-escaped, so it cannot
     * break out of the attribute. Remote images are never requested.
     */
    function safeHref(href) {
        const value = href.replace(/&amp;/g, '&');
        if (/^(https?:\/\/|mailto:)/i.test(value) || (value.startsWith('/') && !value.startsWith('//'))) {
            return href;
        }
        return '';
    }

    function formatInlineMarkdown(escapedLine) {
        const codeSpans = [];
        let processed = escapedLine.replace(/`([^`]+)`/g, (_, code) => {
            const idx = codeSpans.length;
            codeSpans.push(`<code class="inline-code">${code}</code>`);
            return `@@INLINECODE_${idx}@@`;
        });

        // Show the description instead of fetching a remote picture in an air-gapped browser.
        processed = processed.replace(/!\[([^\]]*)\]\([^)\s]+\)/g, (_, alt) => alt || 'تصویر');

        const links = [];
        processed = processed.replace(/\[([^\]]+)\]\(([^)\s]+)\)/g, (match, label, href) => {
            const safe = safeHref(href);
            if (!safe) return match;
            const idx = links.length;
            const external = safe.startsWith('http') ? ' rel="noopener noreferrer" target="_blank"' : '';
            links.push(`<a href="${safe}"${external}>${emphasis(label)}</a>`);
            return `@@LINK_${idx}@@`;
        });

        processed = emphasis(processed);
        processed = processed.replace(/@@LINK_(\d+)@@/g, (_, idx) => links[Number(idx)]);
        processed = processed.replace(/(^|[\s(])((?:https?:\/\/)[^\s<]+)/g, (_, lead, url) => {
            const trimmed = url.replace(/[.,;:!?)]+$/g, '');
            const rest = url.slice(trimmed.length);
            return `${lead}<a href="${trimmed}" rel="noopener noreferrer" target="_blank">${trimmed}</a>${rest}`;
        });
        return processed.replace(/@@INLINECODE_(\d+)@@/g, (_, idx) => codeSpans[Number(idx)]);
    }

    function parsePipeCells(line) {
        let trimmed = line.trim();
        if (trimmed.startsWith('|')) trimmed = trimmed.substring(1);
        if (trimmed.endsWith('|')) trimmed = trimmed.substring(0, trimmed.length - 1);
        return trimmed.split('|').map((c) => c.trim());
    }

    function isTableSeparatorLine(line) {
        const trimmed = line.trim();
        if (!trimmed.includes('|') || !trimmed.includes('-')) return false;
        const cells = parsePipeCells(trimmed);
        return cells.length > 0 && cells.every((c) => /^:?-{2,}:?$/.test(c));
    }

    /** Persian sentences often start with a Latin model name or an API identifier. */
    function textDirection(value) {
        if (/\p{Script=Arabic}/u.test(value)) return 'rtl';
        return /\p{Script=Latin}/u.test(value) ? 'ltr' : 'auto';
    }

    /**
     * Converts raw or partially streamed LLM text into safe HTML.
     */
    function renderMarkdown(rawText, isStreaming) {
        if (!rawText) return '';

        let working = String(rawText).replace(/\r\n/g, '\n');

        // Step A: Handle closed <think>...</think> blocks AND live unclosed <think>... during streaming
        const thinkBlocks = [];
        working = working.replace(/<think>([\s\S]*?)<\/think>/gi, (_, thought) => {
            const cleanThought = thought.trim();
            if (!cleanThought) return '';
            const idx = thinkBlocks.length;
            thinkBlocks.push(
                `<details class="ai-think-box">` +
                    `<summary><i class="bi bi-cpu"></i><span>فرآیند استدلال مدل</span></summary>` +
                    `<div class="ai-think-content" dir="${textDirection(cleanThought)}">${escapeHtml(cleanThought)}</div>` +
                `</details>`
            );
            return `\n@@THINKBLOCK_${idx}@@\n`;
        });

        const openThinkIdx = working.search(/<think>/i);
        if (openThinkIdx !== -1) {
            const liveThought = working.substring(openThinkIdx + 7).trim();
            working = working.substring(0, openThinkIdx);
            const idx = thinkBlocks.length;
            thinkBlocks.push(
                `<details class="ai-think-box" open>` +
                    `<summary><span class="status-dot pulse"></span><span>در حال استدلال مدل...</span></summary>` +
                    `<div class="ai-think-content" dir="${textDirection(liveThought)}">${escapeHtml(liveThought)}</div>` +
                `</details>`
            );
            working += `\n@@THINKBLOCK_${idx}@@\n`;
        }

        // Step B: Handle closed ```lang ... ``` code blocks AND live unclosed ``` during streaming
        const codeBlocks = [];
        working = working.replace(/```([a-zA-Z0-9_+-]*)\n?([\s\S]*?)```/g, (_, lang, code) => {
            const idx = codeBlocks.length;
            const rawLang = (lang || 'code').trim();
            const label = escapeHtml(rawLang);
            const trimmedCode = code.replace(/\n$/, '');
            const encodedRaw = encodeURIComponent(trimmedCode);
            const highlighted = highlightCode(escapeHtml(trimmedCode), rawLang);
            const allowCopy = window.PcbChatCaps && window.PcbChatCaps.copyCode;
            codeBlocks.push(
                `<div class="code-block-wrap">` +
                    `<div class="code-block-header">` +
                        `<span class="mono">${label}</span>` +
                        (allowCopy
                            ? `<button type="button" class="code-copy-btn" data-raw-code="${encodedRaw}" data-click="copyCodeButton">` +
                                `<i class="bi bi-clipboard"></i> کپی</button>`
                            : '') +
                    `</div>` +
                    `<pre><code>${highlighted}</code></pre>` +
                `</div>`
            );
            return `\n@@CODEBLOCK_${idx}@@\n`;
        });

        // Unclosed code fence while streaming
        const openFenceMatch = working.match(/```([a-zA-Z0-9_+-]*)\n?([\s\S]*)$/);
        if (openFenceMatch && isStreaming) {
            const rawLang = (openFenceMatch[1] || 'code').trim();
            const partialCode = openFenceMatch[2] || '';
            const idx = codeBlocks.length;
            codeBlocks.push(
                `<div class="code-block-wrap">` +
                    `<div class="code-block-header"><span class="mono">${escapeHtml(rawLang)}</span><span>...</span></div>` +
                    `<pre><code>${highlightCode(escapeHtml(partialCode), rawLang)}</code></pre>` +
                `</div>`
            );
            working = working.substring(0, openFenceMatch.index) + `\n@@CODEBLOCK_${idx}@@\n`;
        }

        // Line breaks written as HTML stay text inside code, and become real breaks in prose.
        working = working.replace(/<br\s*\/?>/gi, '\n');

        // Recognize only disclosure delimiters outside code. Build the actual markup
        // ourselves so model-provided attributes and arbitrary HTML cannot execute.
        if (isStreaming) {
            const partial = working.match(/\\?<\/?[a-z]*$/i);
            if (partial && ['<details>', '</details>', '<summary>', '</summary>']
                    .some(tag => tag.startsWith(partial[0].replace('\\', '').toLowerCase()))) {
                working = working.slice(0, partial.index);
            }
        }
        working = working.replace(/`[^`\n]*`|\\?<(\/?)(details|summary)(\s+open)?\s*>/gi,
            (match, slash, tag, open) => {
                if (!tag || (open && (slash || tag.toLowerCase() !== 'details'))) return match;
                return '\n<' + slash + tag.toLowerCase() + (open ? ' open' : '') + '>\n';
            });

        // Step C: Line-by-line block structures (GFM tables, headings, lists, blockquotes, paragraphs)
        const lines = working.split('\n');
        const htmlParts = [];
        let listType = null;
        let depth = 0;

        const closeList = () => {
            if (listType) {
                htmlParts.push(`</${listType}>`);
                listType = null;
            }
        };

        for (let i = 0; i < lines.length; i++) {
            const rawLine = lines[i];
            const trimmed = rawLine.trim();

            if ((trimmed === '<details>' || trimmed === '<details open>') && depth < 16) {
                closeList();
                let title = '';
                while (i + 1 < lines.length && !lines[i + 1].trim()) i++;
                if (lines[i + 1]?.trim() === '<summary>') {
                    i++;
                    const parts = [];
                    while (i + 1 < lines.length && !/^<\/?(?:details|summary)\b/.test(lines[i + 1].trim())) {
                        parts.push(lines[++i].trim());
                    }
                    if (lines[i + 1]?.trim() === '</summary>') i++;
                    title = parts.join(' ').trim();
                }
                title ||= 'اطلاعات بیشتر';
                const expanded = trimmed === '<details open>' ? ' open' : '';
                htmlParts.push(`<details class="ai-details"${expanded}><summary dir="${textDirection(title)}">` +
                    formatInlineMarkdown(escapeHtml(title)) + '</summary><div class="ai-details-body">');
                depth++;
                continue;
            }
            if (trimmed === '</details>' && depth > 0) {
                closeList();
                htmlParts.push('</div></details>');
                depth--;
                continue;
            }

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

            // GFM Pipe Table detection
            if (trimmed.includes('|') && i + 1 < lines.length && isTableSeparatorLine(lines[i + 1])) {
                closeList();
                const headers = parsePipeCells(rawLine);
                i += 2; // skip header and separator lines
                const bodyRows = [];
                while (i < lines.length && lines[i].trim().includes('|') && !lines[i].trim().startsWith('@@')) {
                    bodyRows.push(parsePipeCells(lines[i]));
                    i++;
                }
                i--; // step back one line for outer loop increment

                let tableHtml = '<div class="md-table-wrap"><table class="md-table"><thead><tr>';
                headers.forEach((h) => {
                    tableHtml += `<th dir="${textDirection(h)}">${formatInlineMarkdown(escapeHtml(h))}</th>`;
                });
                tableHtml += '</tr></thead><tbody>';
                bodyRows.forEach((row) => {
                    tableHtml += '<tr>';
                    headers.forEach((_, colIdx) => {
                        const cell = row[colIdx] !== undefined ? row[colIdx] : '';
                        tableHtml += `<td dir="${textDirection(cell)}">${formatInlineMarkdown(escapeHtml(cell))}</td>`;
                    });
                    tableHtml += '</tr>';
                });
                tableHtml += '</tbody></table></div>';
                htmlParts.push(tableHtml);
                continue;
            }

            const escaped = escapeHtml(rawLine);

            const headingMatch = escaped.match(/^\s*(#{1,6})\s+(.+)$/);
            if (headingMatch) {
                closeList();
                const level = headingMatch[1].length;
                htmlParts.push(`<h${level} dir="${textDirection(headingMatch[2])}">${formatInlineMarkdown(headingMatch[2])}</h${level}>`);
                continue;
            }

            if (/^\s*(---|\*\*\*)\s*$/.test(escaped)) {
                closeList();
                htmlParts.push('<hr style="border:0;border-top:1px solid var(--border-subtle);margin:0.75rem 0;">');
                continue;
            }

            const quoteMatch = escaped.match(/^\s*&gt;\s?(.*)$/);
            if (quoteMatch) {
                closeList();
                htmlParts.push(`<blockquote dir="${textDirection(quoteMatch[1])}">${formatInlineMarkdown(quoteMatch[1])}</blockquote>`);
                continue;
            }

            const taskMatch = escaped.match(/^\s*[-*+•]\s+\[([ xX])\]\s+(.+)$/);
            if (taskMatch) {
                if (listType !== 'ul') {
                    closeList();
                    listType = 'ul';
                    htmlParts.push('<ul class="task-list">');
                }
                const checked = taskMatch[1].toLowerCase() === 'x' ? ' checked' : '';
                htmlParts.push(`<li class="task-item" dir="${textDirection(taskMatch[2])}">` +
                    `<label><input type="checkbox" disabled${checked}> ${formatInlineMarkdown(taskMatch[2])}</label></li>`);
                continue;
            }

            const ulMatch = escaped.match(/^\s*[-*+•]\s+(.+)$/);
            if (ulMatch) {
                if (listType !== 'ul') {
                    closeList();
                    listType = 'ul';
                    htmlParts.push('<ul>');
                }
                htmlParts.push(`<li dir="${textDirection(ulMatch[1])}">${formatInlineMarkdown(ulMatch[1])}</li>`);
                continue;
            }

            const olMatch = escaped.match(/^\s*(\d+|[۰-۹]+)[.)]\s+(.+)$/);
            if (olMatch) {
                if (listType !== 'ol') {
                    closeList();
                    listType = 'ol';
                    const digits = olMatch[1].replace(/[۰-۹]/g, (digit) => String(digit.charCodeAt(0) - 1776));
                    const start = Number.parseInt(digits, 10);
                    htmlParts.push(Number.isFinite(start) && start > 1 ? `<ol start="${start}">` : '<ol>');
                }
                htmlParts.push(`<li dir="${textDirection(olMatch[2])}">${formatInlineMarkdown(olMatch[2])}</li>`);
                continue;
            }

            closeList();
            htmlParts.push(`<p dir="${textDirection(rawLine)}">${formatInlineMarkdown(escaped)}</p>`);
        }

        closeList();
        // Balance unfinished disclosures while the server is still streaming the body.
        while (depth-- > 0) htmlParts.push('</div></details>');
        return htmlParts.join('');
    }

    async function copyCodeButton(btn) {
        const raw = decodeURIComponent(btn.getAttribute('data-raw-code') || '');
        const ok = await copyToClipboard(raw);
        if (ok) {
            const original = btn.innerHTML;
            btn.innerHTML = '<i class="bi bi-check2"></i> کپی شد';
            setTimeout(() => { btn.innerHTML = original; }, 1800);
        }
    }

    async function copyMessageBubble(btn) {
        const raw = btn.getAttribute('data-raw-msg') || '';
        const ok = await copyToClipboard(raw);
        if (ok) {
            toast('متن پاسخ در حافظه کپی شد', 'success');
            const icon = btn.querySelector('i');
            if (icon) {
                const prev = icon.className;
                icon.className = 'bi bi-check2';
                setTimeout(() => { icon.className = prev; }, 1800);
            }
        }
    }

    // ── 5. Admin Lists ───────────────────────────────────────────────────────

    /**
     * Multi-row selection for an admin table. The form carries one hidden "ids" field and stays hidden until
     * a row is selected. A submit button marked data-reversible skips the confirmation. Only rows of the current page can be selected.
     */
    function bindBulkSelect(tableId, formId) {
        const table = document.getElementById(tableId);
        const form = document.getElementById(formId);
        if (!table || !form) return;
        const all = table.querySelector('[data-bulk-all]');
        const items = Array.from(table.querySelectorAll('[data-bulk-item]'));

        function refresh() {
            const chosen = items.filter((box) => box.checked);
            form.style.display = chosen.length ? 'flex' : 'none';
            form.querySelector('[data-bulk-count]').textContent = chosen.length.toLocaleString('fa-IR');
            form.elements.ids.value = chosen.map((box) => box.value).join(',');
            if (all) {
                all.checked = items.length > 0 && chosen.length === items.length;
                all.indeterminate = chosen.length > 0 && chosen.length < items.length;
            }
            return chosen.length;
        }

        if (all) {
            all.addEventListener('change', () => {
                const state = all.checked;
                items.forEach((box) => { box.checked = state; });
                refresh();
            });
        }
        table.addEventListener('change', (event) => {
            if (event.target.matches('[data-bulk-item]')) refresh();
        });
        form.addEventListener('submit', (event) => {
            const count = refresh();
            if (!count) {
                event.preventDefault();
                return;
            }
            const reversible = event.submitter?.hasAttribute('data-reversible');
            if (reversible || form.dataset.pcbConfirmed === '1') {
                delete form.dataset.pcbConfirmed;
                return;
            }
            event.preventDefault();
            const submitter = event.submitter;
            const text = form.dataset.confirm.replace('{n}', count.toLocaleString('fa-IR'));
            confirmDialog(text, { title: 'تأیید حذف دسته‌جمعی', confirmLabel: 'بله، حذف شود', danger: true })
                .then((ok) => {
                    if (!ok) return;
                    form.dataset.pcbConfirmed = '1';
                    if (submitter && typeof form.requestSubmit === 'function') {
                        form.requestSubmit(submitter);
                    } else {
                        form.submit();
                    }
                });
        });
        // Browsers may restore checked boxes after a reload.
        refresh();
    }

    // ── 6. Global Event Wiring (Dropdowns, Modals, Alerts, Ctrl+K Palette) ───

    let cmdSearchTimer = null;

    async function runCommandPaletteSearch(query) {
        const listEl = document.getElementById('cmdPaletteResults');
        if (!listEl) return;

        const staticLinks = Array.from(document.querySelectorAll('[data-cmd-nav]')).map((el) => ({
            title: el.getAttribute('data-cmd-label') || el.textContent.trim(),
            sub: el.getAttribute('data-cmd-sub') || 'ناوبری سریع',
            href: el.getAttribute('href'),
            icon: el.getAttribute('data-cmd-icon') || 'bi bi-arrow-left-circle'
        }));

        const q = (query || '').trim().toLowerCase();
        const filteredStatic = staticLinks.filter((item) =>
            !q || item.title.toLowerCase().includes(q) || item.sub.toLowerCase().includes(q)
        );

        let sessionItems = [];
        try {
            const res = await fetch('/api/chat/sessions/search?q=' + encodeURIComponent(query || ''));
            if (res.ok && (res.headers.get('content-type') || '').includes('application/json')) {
                const sessions = await res.json();
                sessionItems = (sessions || []).slice(0, 12).map((s) => ({
                    title: s.title || 'مکالمه',
                    sub: (s.chatbotName || '') + (s.updatedAtShamsi ? ' • ' + s.updatedAtShamsi : ''),
                    href: '/chat/' + s.chatbotId + '?sessionId=' + s.id,
                    icon: s.pinned ? 'bi bi-pin-angle-fill' : 'bi bi-chat-text'
                }));
            }
        } catch (e) {}

        const combined = [...filteredStatic, ...sessionItems];
        if (combined.length === 0) {
            listEl.innerHTML = '<div style="padding:1.5rem;text-align:center;color:var(--text-muted);font-size:0.84rem;">موردی یافت نشد</div>';
            return;
        }

        listEl.innerHTML = combined.map((it) => (
            `<a class="cmd-item" href="${escapeHtml(it.href)}">` +
                `<div style="display:flex;align-items:center;gap:0.6rem;min-width:0;">` +
                    `<i class="${escapeHtml(it.icon)}"></i>` +
                    `<span style="font-weight:600;font-size:0.86rem;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${escapeHtml(it.title)}</span>` +
                `</div>` +
                `<span style="font-size:0.73rem;color:var(--text-muted);flex-shrink:0;">${escapeHtml(it.sub)}</span>` +
            `</a>`
        )).join('');
    }

    function openCommandPalette() {
        const dialog = document.getElementById('cmdPaletteDialog');
        if (!dialog) return;
        openDialog('cmdPaletteDialog');
        const input = document.getElementById('cmdPaletteInput');
        if (input) {
            input.value = '';
            runCommandPaletteSearch('');
        }
    }

    document.addEventListener('DOMContentLoaded', () => {
        applyTheme(getPreferredTheme());

        document.querySelectorAll('[data-action="toggle-theme"]').forEach((btn) => {
            btn.addEventListener('click', toggleTheme);
        });

        labelTableCells();
        // The admin menu scrolls sideways on phones, so bring the current page into view.
        document.querySelector('.admin-nav-item.active')?.scrollIntoView({ block: 'nearest', inline: 'center' });

        // Notify admins/managers once per browser session (or whenever count increases) about pending requests.
        const notifBell = document.getElementById('pendingRequestsBell');
        if (notifBell) {
            const pendingCount = Number(notifBell.dataset.pendingRequests || 0);
            const prevNotified = Number(sessionStorage.getItem('pcb_pending_req_notified') || 0);
            if (pendingCount > 0 && pendingCount > prevNotified) {
                toast('شما ' + pendingCount.toLocaleString('fa-IR') + ' درخواست عضویت منتظر بررسی دارید.', 'info');
                sessionStorage.setItem('pcb_pending_req_notified', String(pendingCount));
            }
        } else {
            sessionStorage.removeItem('pcb_pending_req_notified');
        }

        // Dismissible alerts
        document.querySelectorAll('[data-dismiss-alert]').forEach((btn) => {
            btn.addEventListener('click', () => btn.closest('.pcb-alert')?.remove());
        });

        // Dialog close buttons & backdrop click
        document.querySelectorAll('[data-close-dialog]').forEach((btn) => {
            btn.addEventListener('click', () => closeDialog(btn.closest('.pcb-dialog-backdrop')));
        });
        document.querySelectorAll('.pcb-dialog-backdrop').forEach((backdrop) => {
            const panel = backdrop.querySelector('.pcb-dialog');
            panel?.setAttribute('role', 'dialog');
            panel?.setAttribute('aria-modal', 'true');
            const title = panel?.querySelector('.pcb-dialog-title');
            if (title) {
                if (!title.id) title.id = backdrop.id + '-title';
                panel.setAttribute('aria-labelledby', title.id);
            }
            // Recompute the visible controls after conditional fields or search results change.
            backdrop.addEventListener('keydown', (event) => {
                if (event.key !== 'Tab') return;
                const visible = Array.from(backdrop.querySelectorAll(dialogControls))
                    .filter(control => control.getClientRects().length > 0);
                const first = visible.at(0);
                const last = visible.at(-1);
                const boundary = event.shiftKey ? first : last;
                if (boundary && document.activeElement === boundary) {
                    event.preventDefault();
                    (event.shiftKey ? last : first).focus();
                }
            });
            backdrop.addEventListener('click', (e) => {
                if (e.target === backdrop) {
                    closeDialog(backdrop);
                }
            });
        });

        // Dropdown toggles
        document.querySelectorAll('[data-dropdown-toggle]').forEach((toggle) => {
            toggle.addEventListener('click', (e) => {
                e.preventDefault();
                e.stopPropagation();
                const parent = toggle.closest('.pcb-dropdown');
                const wasOpen = parent?.classList.contains('open');
                document.querySelectorAll('.pcb-dropdown.open').forEach((d) => d.classList.remove('open'));
                if (parent && !wasOpen) {
                    parent.classList.add('open');
                }
            });
        });
        document.addEventListener('click', () => {
            document.querySelectorAll('.pcb-dropdown.open').forEach((d) => d.classList.remove('open'));
        });

        // Command palette input & Ctrl+K shortcut
        document.querySelectorAll('[data-action="open-cmd-palette"]').forEach((btn) => {
            btn.addEventListener('click', openCommandPalette);
        });
        const cmdInput = document.getElementById('cmdPaletteInput');
        if (cmdInput) {
            cmdInput.addEventListener('input', () => {
                clearTimeout(cmdSearchTimer);
                cmdSearchTimer = setTimeout(() => runCommandPaletteSearch(cmdInput.value), 140);
            });
        }
        document.addEventListener('keydown', (e) => {
            if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
                if (document.getElementById('cmdPaletteDialog')) {
                    e.preventDefault();
                    openCommandPalette();
                }
            } else if (e.key === 'Escape') {
                document.querySelectorAll('.pcb-dialog-backdrop.open').forEach((d) => closeDialog(d));
                document.querySelectorAll('.pcb-dropdown.open').forEach((d) => d.classList.remove('open'));
            }
        });
    });

    /**
     * Named handlers for data-click, data-change, data-input and data-submit attributes.
     * The content security policy forbids inline handlers. Only names registered here can run,
     * and one listener per event also covers elements that are added later.
     */
    const registeredActions = new Map();

    function actions(handlers) {
        Object.entries(handlers).forEach(([name, handler]) => registeredActions.set(name, handler));
    }

    ['click', 'change', 'input', 'submit'].forEach((type) => {
        const attribute = 'data-' + type;
        document.addEventListener(type, (event) => {
            const el = event.target.closest?.('[' + attribute + ']');
            if (el) registeredActions.get(el.getAttribute(attribute))?.(el, event);
        });
    });

    // Destructive forms carry data-confirm-submit, and any POST form targeting /delete or /remove
    // automatically shows the RTL confirmation modal popup before submitting.
    document.addEventListener('submit', (event) => {
        const form = event.target;
        if (!(form instanceof HTMLFormElement)) return;
        if (form.dataset.pcbConfirmed === '1') {
            delete form.dataset.pcbConfirmed;
            return;
        }
        // Bulk forms manage their own selection-aware confirmation inside bindBulkSelect.
        if (form.dataset.confirm) return;

        const submitter = event.submitter;
        const effectiveAction = (submitter?.getAttribute('formaction') || form.getAttribute('action') || '').split('?')[0];
        const isDeleteAction = form.method?.toLowerCase() === 'post' && /\/(delete|remove)$/.test(effectiveAction);
        const question = form.dataset.confirmSubmit || (isDeleteAction ? 'آیا از حذف این رکورد اطمینان دارید؟' : '');
        if (!question) return;

        event.preventDefault();
        const destructive = isDeleteAction || /حذف|ابطال/.test(question);
        confirmDialog(question, {
            title: destructive ? 'تأیید حذف' : 'تأیید عملیات',
            confirmLabel: destructive ? 'بله، حذف شود' : 'تأیید و ادامه',
            danger: destructive
        }).then((ok) => {
            if (!ok) return;
            form.dataset.pcbConfirmed = '1';
            if (submitter && typeof form.requestSubmit === 'function') {
                form.requestSubmit(submitter);
            } else {
                form.submit();
            }
        });
    }, true);

    // An action on a list row returns to the same search and page. See ListStateInterceptor.
    document.addEventListener('submit', (event) => {
        const form = event.target;
        if (form.method !== 'post' || !window.location.search || !document.getElementById('listFilter')) return;
        let field = form.elements.listState;
        if (!field) {
            field = document.createElement('input');
            field.type = 'hidden';
            field.name = 'listState';
            form.append(field);
        }
        field.value = window.location.search;
    }, true);

    /** Reloads the nearest offline numeric CAPTCHA image with a cache-busting timestamp. */
    function refreshCaptcha(btn) {
        const scope = btn.closest('.captcha-row') || btn.closest('form') || document;
        const img = scope.querySelector('[data-captcha-img]');
        if (img) {
            const base = img.dataset.src || '/captcha/image';
            img.src = base + (base.includes('?') ? '&' : '?') + 't=' + Date.now();
        }
        const input = scope.querySelector('input[name="captcha"]');
        if (input) {
            input.value = '';
            input.focus();
        }
    }

    actions({
        copyCodeButton,
        copyMessageBubble,
        refreshCaptcha,
        openDialog: (el) => openDialog(el.dataset.target),
        print: () => window.print(),
        submitListFilter: (el) => el.form.requestSubmit()
    });

    window.PcbUI = {
        actions,
        toggleTheme,
        openDialog,
        closeDialog,
        confirm: confirmDialog,
        openCommandPalette,
        toast,
        copyToClipboard,
        escapeHtml,
        renderMarkdown,
        textDirection,
        copyCodeButton,
        copyMessageBubble,
        bindBulkSelect
    };
})();
