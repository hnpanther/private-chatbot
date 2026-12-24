/** Isolated public chatbot client: SSE token streaming, abort control, and session budget display. */
(() => {
    'use strict';
    const slug = document.body.dataset.publicSlug;
    const maxChars = Number(document.body.dataset.maxChars || 2000);
    const ui = window.PcbUI;

    const messagesEl = document.getElementById('publicMessages');
    const emptyEl = document.getElementById('publicEmptyState');
    const formEl = document.getElementById('publicChatForm');
    const inputEl = document.getElementById('publicPromptInput');
    const sendBtn = document.getElementById('publicSendBtn');
    const stopBtn = document.getElementById('publicStopBtn');
    const resetBtn = document.getElementById('publicResetBtn');
    const usagePill = document.getElementById('publicUsagePill');
    const charHint = document.getElementById('publicCharHint');
    const errorBox = document.getElementById('publicErrorBox');
    const errorText = document.getElementById('publicErrorText');
    const errorClose = document.getElementById('publicErrorClose');

    let abortController = null;

    function showError(msg) {
        if (!errorBox || !errorText) return;
        errorText.textContent = msg || 'خطایی رخ داد.';
        errorBox.style.display = 'flex';
    }

    function hideError() {
        if (errorBox) errorBox.style.display = 'none';
    }

    function updateUsage(usage) {
        if (!usagePill || !usage || !usage.sessionLimit || usage.sessionLimit <= 0) return;
        usagePill.textContent = 'سقف نشست: ' + usage.tokensUsed + ' / ' + usage.sessionLimit + ' توکن';
        if (usage.remaining === 0) {
            usagePill.className = 'pcb-badge pcb-badge-warning';
        }
    }

    function setBusy(busy) {
        if (sendBtn) sendBtn.disabled = busy;
        if (inputEl) inputEl.disabled = busy;
        if (stopBtn) stopBtn.style.display = busy ? '' : 'none';
    }

    function appendTurn(role, initialText) {
        if (emptyEl) emptyEl.style.display = 'none';
        const row = document.createElement('div');
        row.className = 'pcb-card';
        row.style.padding = '0.85rem 1rem';
        row.style.alignSelf = role === 'USER' ? 'flex-start' : 'stretch';
        row.style.maxWidth = role === 'USER' ? '85%' : '100%';
        if (role === 'USER') {
            row.style.background = 'var(--brand-soft)';
        }
        const label = document.createElement('div');
        label.style.fontSize = '0.73rem';
        label.style.color = 'var(--text-muted)';
        label.style.marginBottom = '0.35rem';
        label.textContent = role === 'USER' ? 'شما' : 'دستیار';

        const bubble = document.createElement('div');
        bubble.className = 'ai-markdown';
        bubble.dir = 'auto';
        if (role === 'USER') {
            bubble.textContent = initialText || '';
            bubble.style.whiteSpace = 'pre-wrap';
        } else {
            bubble.innerHTML = initialText ? ui.renderMarkdown(initialText, true) : '<span style="color:var(--text-muted);">در حال پاسخ‌گویی...</span>';
        }

        const sources = document.createElement('div');
        sources.style.display = 'none';
        sources.style.marginTop = '0.55rem';
        sources.style.paddingTop = '0.45rem';
        sources.style.borderTop = '1px solid var(--border-default)';
        sources.style.fontSize = '0.76rem';
        sources.style.color = 'var(--text-muted)';

        row.append(label, bubble, sources);
        messagesEl.append(row);
        messagesEl.scrollTop = messagesEl.scrollHeight;
        return { row, bubble, sources };
    }

    function renderCitations(container, citations) {
        if (!container || !Array.isArray(citations) || citations.length === 0) return;
        container.replaceChildren();
        const title = document.createElement('strong');
        title.textContent = 'منابع: ';
        container.append(title);
        citations.forEach((c, idx) => {
            if (idx > 0) container.append(document.createTextNode(' ، '));
            const chip = document.createElement('span');
            chip.className = 'pcb-badge pcb-badge-neutral';
            chip.textContent = c.location ? (c.source + ' (' + c.location + ')') : c.source;
            container.append(chip);
        });
        container.style.display = '';
    }

    async function sendPrompt(message) {
        hideError();
        appendTurn('USER', message);
        const assistant = appendTurn('ASSISTANT', '');
        let accumulated = '';

        abortController = new AbortController();
        setBusy(true);

        try {
            const resp = await fetch('/api/public/chat/' + encodeURIComponent(slug) + '/stream', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ message }),
                signal: abortController.signal
            });
            if (!resp.ok) {
                let errMsg = 'درخواست پذیرفته نشد.';
                try {
                    const data = await resp.json();
                    if (data && data.errorMessage) errMsg = data.errorMessage;
                } catch { /* ignore */ }
                assistant.row.remove();
                showError(errMsg);
                return;
            }

            const reader = resp.body.getReader();
            const decoder = new TextDecoder('utf-8');
            let buffer = '';
            let currentEvent = 'message';

            while (true) {
                const { value, done } = await reader.read();
                if (done) break;
                buffer += decoder.decode(value, { stream: true });
                const lines = buffer.split(/\r?\n/);
                buffer = lines.pop() || '';
                for (const line of lines) {
                    if (line.startsWith('event:')) {
                        currentEvent = line.slice(6).trim();
                    } else if (line.startsWith('data:')) {
                        const raw = line.slice(5).trim();
                        if (!raw) continue;
                        let payload;
                        try { payload = JSON.parse(raw); } catch { continue; }
                        if (currentEvent === 'token' && payload.delta) {
                            accumulated += payload.delta;
                            assistant.bubble.innerHTML = ui.renderMarkdown(accumulated, true);
                            messagesEl.scrollTop = messagesEl.scrollHeight;
                        } else if (currentEvent === 'citations' && payload.citations) {
                            renderCitations(assistant.sources, payload.citations);
                        } else if (currentEvent === 'usage') {
                            updateUsage(payload);
                        } else if (currentEvent === 'done' && payload.usage) {
                            updateUsage(payload.usage);
                        } else if (currentEvent === 'error') {
                            showError(payload.errorMessage || 'خطا در دریافت پاسخ');
                        }
                    } else if (line === '') {
                        currentEvent = 'message';
                    }
                }
            }
            if (accumulated) {
                assistant.bubble.innerHTML = ui.renderMarkdown(accumulated, false);
            }
        } catch (err) {
            if (err && err.name === 'AbortError') {
                if (accumulated) {
                    assistant.bubble.innerHTML = ui.renderMarkdown(accumulated, false);
                } else {
                    assistant.bubble.textContent = 'تولید پاسخ متوقف شد.';
                }
            } else {
                showError('ارتباط با سرور قطع شد. لطفاً دوباره تلاش کنید.');
            }
        } finally {
            abortController = null;
            setBusy(false);
            inputEl?.focus();
        }
    }

    formEl?.addEventListener('submit', (e) => {
        e.preventDefault();
        const text = (inputEl?.value || '').trim();
        if (!text) return;
        if (text.length > maxChars) {
            showError('طول پیام بیش از حد مجاز است.');
            return;
        }
        inputEl.value = '';
        if (charHint) charHint.textContent = 'حداکثر ' + maxChars + ' کاراکتر';
        sendPrompt(text);
    });

    inputEl?.addEventListener('keydown', (e) => {
        if (e.key === 'Enter' && !e.shiftKey) {
            e.preventDefault();
            formEl?.requestSubmit();
        }
    });

    inputEl?.addEventListener('input', () => {
        if (!charHint) return;
        const len = inputEl.value.length;
        charHint.textContent = len + ' / ' + maxChars + ' کاراکتر';
    });

    stopBtn?.addEventListener('click', () => abortController?.abort());
    errorClose?.addEventListener('click', hideError);

    resetBtn?.addEventListener('click', async () => {
        if (abortController) abortController.abort();
        try {
            const resp = await fetch('/api/public/chat/' + encodeURIComponent(slug) + '/reset', { method: 'POST' });
            if (resp.ok) {
                const data = await resp.json();
                if (data.usage) updateUsage(data.usage);
            }
        } catch { /* ignore */ }
        messagesEl.querySelectorAll('.pcb-card').forEach(card => {
            if (card !== emptyEl) card.remove();
        });
        if (emptyEl) emptyEl.style.display = '';
        hideError();
    });
})();
