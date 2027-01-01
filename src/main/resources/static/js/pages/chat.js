/** Chat workspace: streaming replies, sessions and mobile drawers. */
/** Values the server renders into the chatConfig data block. Data blocks are never executed. */
const {
    selectedBotId,
    selectedBotIcon,
    activeSessionId,
    defaultThinking,
    canViewCitations,
    canToggleThinking,
    canUseAdvTools,
    canCopyReply,
    canCopyCode,
    canDownloadVisual,
    canAttachFile,
    canDownloadAttachment,
    canDownloadImage,
    canViewImageThumbnail,
    canViewOcrText,
    attachmentMaxBytes,
    attachmentMaxFiles,
    attachmentExtensions,
    csrfToken,
    csrfHeader,
    canGiveFeedback
} = JSON.parse(document.getElementById('chatConfig').textContent);

window.PcbChatCaps = {
    copyReply: canCopyReply,
    copyCode: canCopyCode,
    downloadVisual: canDownloadVisual,
    attach: canAttachFile,
    downloadAttachment: canDownloadAttachment
};

let currentSessionId     = activeSessionId;
let thinkingEnabledState = defaultThinking;
let activeAbortCtrl      = null;
let lastUserPromptText   = '';
let temporaryChatMode    = false;
let temporaryTurns       = [];
let activeFolderFilter   = '';
let cachedSlashPrompts   = null;

function scrollToBottom(force) {
    const area = document.getElementById('messagesArea');
    if (!area) return;
    const nearBottom = (area.scrollHeight - area.scrollTop - area.clientHeight) < 160;
    if (force || nearBottom) {
        area.scrollTop = area.scrollHeight;
    }
}

function toShamsi(date) {
    const gy = date.getFullYear(), gm = date.getMonth() + 1, gd = date.getDate();
    const gDays = [31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31];
    const jDays = [31, 31, 31, 31, 31, 31, 30, 30, 30, 30, 30, 29];
    const gyOffset = gy - 1600;
    const gmOffset = gm - 1;
    const gdOffset = gd - 1;

    let gDayNo = 365 * gyOffset
        + Math.floor((gyOffset + 3) / 4)
        - Math.floor((gyOffset + 99) / 100)
        + Math.floor((gyOffset + 399) / 400);
    for (let i = 0; i < gmOffset; i++) gDayNo += gDays[i];
    if (gmOffset > 1 && ((gy % 4 === 0 && gy % 100 !== 0) || (gy % 400 === 0))) gDayNo++;
    gDayNo += gdOffset;

    let jDayNo = gDayNo - 79;
    const jNp = Math.floor(jDayNo / 12053);
    jDayNo %= 12053;

    let jy = 979 + 33 * jNp + 4 * Math.floor(jDayNo / 1461);
    jDayNo %= 1461;
    if (jDayNo >= 366) {
        jy += Math.floor((jDayNo - 1) / 365);
        jDayNo = (jDayNo - 1) % 365;
    }
    let jm = 0;
    while (jm < 11 && jDayNo >= jDays[jm]) {
        jDayNo -= jDays[jm];
        jm++;
    }
    const jd = jDayNo + 1;
    const h = String(date.getHours()).padStart(2, '0');
    const mi = String(date.getMinutes()).padStart(2, '0');
    const raw = `${jy}/${String(jm + 1).padStart(2, '0')}/${String(jd).padStart(2, '0')} - ${h}:${mi}`;
    return raw.replace(/[0-9]/g, d => '۰۱۲۳۴۵۶۷۸۹'[d]);
}

function toggleThinkingMode() {
    thinkingEnabledState = !thinkingEnabledState;
    const btn = document.getElementById('thinkingToggleBtn');
    const lbl = document.getElementById('thinkingToggleLabel');
    if (btn) btn.classList.toggle('on', thinkingEnabledState);
    if (lbl) lbl.textContent = thinkingEnabledState ? 'استدلال عمیق: روشن' : 'پاسخ سریع (بدون استدلال)';
}

function fillStarterPrompt(chip) {
    const input = document.getElementById('userInput');
    if (!input) return;
    input.value = chip.getAttribute('data-prompt') || '';
    input.dispatchEvent(new Event('input'));
    input.focus();
}

function toggleDrawer(drawerId) {
    const el = document.getElementById(drawerId);
    const backdrop = document.getElementById('mobileBackdrop');
    if (!el) return;
    const willOpen = !el.classList.contains('drawer-open');
    closeMobileDrawers();
    if (willOpen) {
        el.classList.add('drawer-open');
        backdrop?.classList.add('show');
    }
}

function closeMobileDrawers() {
    document.getElementById('chatbotSidebar')?.classList.remove('drawer-open');
    document.getElementById('sessionSidebar')?.classList.remove('drawer-open');
    document.getElementById('mobileBackdrop')?.classList.remove('show');
}

/** Renders interactive grounded RAG citation pills + expandable snippet drawer beneath an AI message. */
function populateCitationsBar(container, citations) {
    if (!container || !Array.isArray(citations) || citations.length === 0) return;
    container.innerHTML = '';

    const pillsWrap = document.createElement('div');
    pillsWrap.className = 'rag-citations-pills';

    const label = document.createElement('span');
    label.style.cssText = 'font-size:0.72rem;color:var(--text-muted);font-weight:600;';
    label.innerHTML = '<i class="bi bi-journal-bookmark-fill" style="color:var(--brand);"></i> اسناد بازیابی‌شده:';
    pillsWrap.appendChild(label);

    const previewBox = document.createElement('div');
    previewBox.className = 'rag-citation-preview';


    citations.forEach((cit) => {
        const pill = document.createElement('button');
        pill.type = 'button';
        pill.className = 'rag-citation-pill';
        const locText = cit.location ? ` • ${cit.location}` : '';
        pill.innerHTML = `<i class="bi bi-file-earmark-text"></i><span>${window.PcbUI.escapeHtml(cit.source + locText)}</span>`;
        // Only administrator responses include retrieval methods. Legacy citations have none.
        const labels = {SEMANTIC: 'معنایی (RAG)', KEYWORD: 'کلیدواژه', EXACT: 'تطبیق دقیق', METADATA: 'شناسنامهٔ سند'};
        for (const method of cit.methods || []) {
            if (!Object.hasOwn(labels, method)) continue;
            const badge = document.createElement('span');
            badge.className = 'rag-method';
            badge.textContent = labels[method];
            if (method === 'SEMANTIC' && Number.isFinite(cit.semanticScore)) {
                const percent = new Intl.NumberFormat('fa-IR', {style: 'percent', maximumFractionDigits: 1});
                badge.textContent += ' · ' + percent.format(cit.semanticScore);
                badge.title = 'بیشترین شباهت معنایی قطعه‌های بازیابی‌شده از این بخش';
            }
            pill.appendChild(badge);
        }
        pill.addEventListener('click', () => {
            const wasActive = pill.classList.contains('active');
            pillsWrap.querySelectorAll('.rag-citation-pill').forEach(p => p.classList.remove('active'));
            if (wasActive) {
                previewBox.classList.remove('open');
            } else {
                pill.classList.add('active');
                previewBox.textContent = cit.snippet || 'بخشی از سند بازیابی‌شده در پایگاه دانش';
                previewBox.dir = window.PcbUI.textDirection(previewBox.textContent);
                previewBox.classList.add('open');
            }
        });
        pillsWrap.appendChild(pill);
    });

    container.appendChild(pillsWrap);
    // Diagnostics are removed by the server before non-admin responses are serialized.
    const trace = citations[0]?.diagnostics;
    if (trace) {
        const panel = document.createElement('details');
        const caption = document.createElement('summary');
        caption.textContent = 'جزئیات بازیابی اسناد';
        panel.appendChild(caption);
        const fields = [
            ['نوع درخواست',trace.intent],['نوع سند',trace.documentType],['شناسه',trace.identifiers],
            ['فایل‌های مجاز این نوع',trace.accessibleFiles],['گروه‌های منتخب',trace.matchedGroups],
            ['فایل‌های منتخب',trace.matchedFiles],['قطعات موجود',trace.candidateChunks],
            ['قطعات منتخب',trace.selectedChunks],['تولید پاسخ',trace.modelUsed ? 'مدل' : 'مستقیم']
        ];
        for (const [label, value] of fields) {
            if (value === '') continue;
            const line = document.createElement('div');
            line.textContent = label + ' · ' + value;
            panel.appendChild(line);
        }
        container.appendChild(panel);
    }
    container.appendChild(previewBox);
}

function appendUserTurn(text) {
    const placeholder = document.getElementById('emptyConversationPlaceholder');
    if (placeholder) placeholder.hidden = true;
    const inner = document.getElementById('messagesInner');
    const row = document.createElement('div');
    row.className = 'turn-row user';
    row.setAttribute('data-msg-role', 'USER');
    row.innerHTML = `
        <div class="turn-avatar user"><i class="bi bi-person"></i></div>
        <div class="turn-body-col">
            <div class="turn-bubble" dir="${window.PcbUI.textDirection(text)}">${window.PcbUI.escapeHtml(text)}</div>
            <div class="turn-meta"><span class="turn-time">${toShamsi(new Date())}</span></div>
        </div>
    `;
    inner.appendChild(row);
    scrollToBottom(true);
    return row;
}

function createStreamingAssistantTurn() {

    const inner = document.getElementById('messagesInner');
    const row = document.createElement('div');
    row.className = 'turn-row ai';
    row.setAttribute('data-msg-role', 'ASSISTANT');
    const timeStr = toShamsi(new Date());
    row.innerHTML = `
        <div class="turn-avatar ai"><i class="${window.PcbUI.escapeHtml(selectedBotIcon)}"></i></div>
        <div class="turn-body-col">
            <div class="turn-bubble streaming"><span style="color:var(--text-muted);font-size:0.84rem;">در حال تولید پاسخ...</span></div>
            <div class="rag-citations-bar"></div>
            <div class="turn-meta">
                <span class="turn-time">${timeStr}</span>
                ${canCopyReply ? '<button type="button" class="turn-action-btn copy-btn" style="display:none;" title="کپی متن پاسخ"><i class="bi bi-clipboard"></i><span>کپی</span></button>' : ''}
                <button type="button" class="turn-action-btn regenerate-btn" style="display:none;" data-click="regenerateLastReply" title="تولید مجدد پاسخ">
                    <i class="bi bi-arrow-clockwise"></i><span>بازتولید</span>
                </button>
            </div>
        </div>
    `;
    inner.appendChild(row);
    scrollToBottom(true);
    return {
        row,
        bubble: row.querySelector('.turn-bubble'),
        citationsBar: row.querySelector('.rag-citations-bar'),
        copyBtn: row.querySelector('.copy-btn'),
        regenBtn: row.querySelector('.regenerate-btn')
    };
}

function insertNewSessionInSidebar(sessionId, title) {
    const container = document.getElementById('sessionListContainer');
    if (!container) return;
    document.getElementById('emptySessionsHint')?.remove();
    container.querySelectorAll('.session-row.active').forEach(el => el.classList.remove('active'));

    const row = document.createElement('div');
    row.className = 'session-row active';
    row.setAttribute('data-session-row', sessionId);
    row.setAttribute('data-folder', '');
    row.innerHTML = `
        <a href="/chat/${selectedBotId}?sessionId=${sessionId}" class="session-link">
            <i class="bi bi-chat-text" style="margin-top:3px;font-size:0.78rem;flex-shrink:0;"></i>
            <div style="min-width:0;flex:1;">
                <div class="session-title-line">
                    <div class="session-title-text" data-session-title="${sessionId}">${window.PcbUI.escapeHtml(title || 'مکالمه جدید')}</div>
                </div>
                <div class="session-date-text">${toShamsi(new Date())}</div>
            </div>
        </a>
        <div class="session-actions">
            ${canUseAdvTools ? `
            <button type="button" class="session-act-btn session-pin-btn" data-sessionid="${sessionId}" data-click="togglePinSession" title="سنجاق کردن">
                <i class="bi bi-pin-angle"></i>
            </button>
            <button type="button" class="session-act-btn" data-sessionid="${sessionId}" data-title="${window.PcbUI.escapeHtml(title || '')}" data-click="openRenameSessionDialog" title="تغییر نام">
                <i class="bi bi-pencil"></i>
            </button>` : ''}
            <button type="button" class="session-act-btn" data-sessionid="${sessionId}" data-folder="" data-click="openFolderSessionDialog" title="دسته‌بندی پوشه">
                <i class="bi bi-folder"></i>
            </button>
            <button type="button" class="session-act-btn danger" data-sessionid="${sessionId}" data-botid="${selectedBotId}" data-isactive="true" data-click="deleteSession" title="حذف">
                <i class="bi bi-trash3"></i>
            </button>
        </div>
    `;
    container.prepend(row);

    const exportBtn = document.getElementById('exportSessionBtn');
    if (exportBtn) {
        exportBtn.href = `/api/chat/session/${sessionId}/export`;
        exportBtn.style.display = '';
    }
}

function setStreamingUiState(streaming) {
    const btn = document.getElementById('sendStopBtn');
    const icon = document.getElementById('sendStopIcon');
    const status = document.getElementById('streamingStatusHint');
    if (!btn || !icon) return;
    if (streaming) {
        btn.classList.add('stopping');
        btn.title = 'توقف تولید پاسخ';
        icon.className = 'bi bi-stop-fill';
        if (status) status.textContent = 'در حال نوشتن پاسخ…';
    } else {
        btn.classList.remove('stopping');
        btn.title = 'ارسال پیام';
        icon.className = 'bi bi-send-fill';
        if (status) status.textContent = 'آماده دریافت پیام';
    }
}

/** Streams tokens in real time from POST /api/chat/stream using fetch + ReadableStream + AbortController. */
async function startStreamRequest(messageText, isRegenerate) {
    if (!selectedBotId || activeAbortCtrl) return;

    // Keep the previous answer until the server admits this turn.
    const previous = document.querySelector('.regenerate-btn')?.closest('.turn-row');
    const userRow = isRegenerate ? null : appendUserTurn(messageText);

    const assistantUi = createStreamingAssistantTurn();
    activeAbortCtrl = new AbortController();
    setStreamingUiState(true);

    assistantUi.blocks = [];
    let fullText = '';
    let renderFrame = null;

    const scheduleMarkdownRender = (isLive) => {
        if (renderFrame !== null) return;
        renderFrame = requestAnimationFrame(() => {
            renderFrame = null;
            window.RichReply.render(assistantUi.bubble, fullText, assistantUi.blocks, isLive);
            scrollToBottom(false);
        });
    };

    try {
        const turnHasFile = !isRegenerate && (window.PcbAttachments?.claimIds().length > 0);
        const url = `/api/chat/stream${isRegenerate ? '?regenerate=true' : ''}`;
        const res = await fetch(url, {
            method: 'POST',
            headers: {
                'Content-Type': 'application/json',
                'Accept': 'text/event-stream',
                [csrfHeader]: csrfToken
            },
            body: JSON.stringify({
                chatbotId: selectedBotId,
                sessionId: temporaryChatMode ? null : currentSessionId,
                message: messageText,
                thinkingEnabled: canToggleThinking ? thinkingEnabledState : null,
                attachmentIds: (!temporaryChatMode && window.PcbAttachments) ? window.PcbAttachments.claimIds() : [],
                retrievalMode: document.getElementById('retrievalMode')?.value || 'AUTO',
                temporary: temporaryChatMode,
                temporaryHistory: temporaryChatMode ? temporaryTurns.slice(-12) : null
            }),
            signal: activeAbortCtrl.signal
        });

        if (!res.ok) {
            let errMsg = 'خطا در ارتباط با سرویس هوش مصنوعی';
            try {
                const errJson = await res.json();
                if (errJson.errorMessage) errMsg = errJson.errorMessage;
            } catch (e) {}
            // Rejected turns never entered the history. Restore the draft for retry.
            assistantUi.row.remove();
            userRow?.remove();
            const placeholder = document.getElementById('emptyConversationPlaceholder');
            if (placeholder && !document.querySelector('.turn-row')) placeholder.hidden = false;
            const input = document.getElementById('userInput');
            if (!isRegenerate && !input.value) {
                input.value = messageText;
                input.dispatchEvent(new Event('input'));
            }
            window.PcbUI.toast(errMsg, 'error');
            return;
        }
        if (!isRegenerate) window.PcbAttachments?.markBound();

        document.getElementById('emptyConversationPlaceholder')?.remove();
        lastUserPromptText = messageText;
        // The server keeps the earlier reply until a new one exists, so the page does the same.
        if (isRegenerate && previous) previous.hidden = true;
        else previous?.querySelector('.regenerate-btn')?.remove();
        const reader = res.body.getReader();
        const decoder = new TextDecoder('utf-8');
        let buffer = '';

        while (true) {
            const { value, done } = await reader.read();
            if (done) break;
            buffer += decoder.decode(value, { stream: true });

            let boundary;
            while ((boundary = buffer.indexOf('\n\n')) !== -1) {
                const rawEvent = buffer.substring(0, boundary);
                buffer = buffer.substring(boundary + 2);
                // Only remove the replaced reply once the server emits a committed 'done' event (A12).
                if (isRegenerate && rawEvent.startsWith('event:done') || rawEvent.startsWith('event: done')) {
                    previous?.remove();
                }
                handleSseFrame(rawEvent, assistantUi, turnHasFile, (delta) => {
                    fullText += delta;
                    scheduleMarkdownRender(true);
                }, (errText) => {
                    fullText += `\n\n❌ **خطا:** ${errText}`;
                    scheduleMarkdownRender(false);
                }, (replacedText) => {
                    fullText = replacedText;
                    scheduleMarkdownRender(false);
                });
            }
        }
    } catch (err) {
        if (err.name === 'AbortError') {
            if (!fullText) {
                fullText = '⏹ *تولید پاسخ توسط کاربر متوقف شد.*';
            }
            window.PcbUI.toast('تولید پاسخ متوقف شد', 'info');
        } else {
            fullText = fullText
                ? fullText + `\n\n❌ **خطا:** ${err.message}`
                : `❌ **خطا:** ${err.message || 'ارتباط با سرور قطع شد.'}`;
        }
    } finally {
        if (renderFrame !== null) cancelAnimationFrame(renderFrame);
        activeAbortCtrl = null;
        setStreamingUiState(false);
        assistantUi.bubble.classList.remove('streaming');
        window.RichReply.render(assistantUi.bubble, fullText || 'پاسخی دریافت نشد.', assistantUi.blocks, false);
        // No new reply arrived. Show the earlier one again, above the message about the failure.
        const restored = isRegenerate && previous?.isConnected;
        if (restored) previous.hidden = false;

        if (fullText && temporaryChatMode) {
            temporaryTurns.push({ role: 'USER', content: messageText });
            temporaryTurns.push({ role: 'ASSISTANT', content: fullText });
        }
        if (fullText && assistantUi.copyBtn) {
            assistantUi.copyBtn.style.display = '';
            assistantUi.copyBtn.setAttribute('data-raw-msg', fullText);
            assistantUi.copyBtn.addEventListener('click', () => window.PcbUI.copyMessageBubble(assistantUi.copyBtn));
        }
        if (currentSessionId && canUseAdvTools && !restored) {
            assistantUi.regenBtn.style.display = '';
        }
        scrollToBottom(false);
        document.getElementById('userInput')?.focus();
    }
}

/** PDF for the whole saved answer, and one workbook link for each validated table. */
function mountReplyExports(row, blocks) {
    if (!row || row.getAttribute('data-msg-role') !== 'ASSISTANT') return;
    const id = row.dataset.messageId;
    const meta = row.querySelector('.turn-meta');
    if (!id || !meta || meta.querySelector('.reply-export')) return;
    const pdf = document.createElement('a');
    pdf.className = 'turn-action-btn reply-export';
    pdf.href = '/api/chat/message/' + encodeURIComponent(id) + '/export?format=pdf';
    pdf.title = 'دریافت PDF';
    pdf.innerHTML = '<i class="bi bi-file-earmark-pdf"></i><span>PDF</span>';
    const hasVisuals = (blocks || []).some(b => b && (b.type === 'chart' || b.type === 'mermaid'));
    if (hasVisuals && window.PcbChatCaps?.downloadVisual && window.RichReply?.captureVisuals) {
        pdf.addEventListener('click', async (event) => {
            event.preventDefault();
            if (pdf.dataset.busy === 'true') return;
            pdf.dataset.busy = 'true';
            try {
                const bubble = row.querySelector('.turn-bubble');
                const images = await window.RichReply.captureVisuals(bubble);
                const headers = { 'Content-Type': 'application/json' };
                if (csrfHeader && csrfToken) headers[csrfHeader] = csrfToken;
                const resp = await fetch('/api/chat/message/' + encodeURIComponent(id) + '/export?format=pdf', {
                    method: 'POST',
                    headers,
                    body: JSON.stringify({ images })
                });
                if (!resp.ok) {
                    const errText = await resp.text();
                    window.PcbUI?.toast(errText || 'خطا در ساخت فایل PDF', 'error');
                    return;
                }
                const blob = await resp.blob();
                const url = URL.createObjectURL(blob);
                const link = document.createElement('a');
                link.href = url;
                link.download = 'reply-' + id + '.pdf';
                link.click();
                setTimeout(() => URL.revokeObjectURL(url), 15000);
            } catch {
                window.location.href = pdf.href;
            } finally {
                delete pdf.dataset.busy;
            }
        });
    }
    meta.append(pdf);
    (blocks || []).forEach((block, index) => {
        if (!block || block.type !== 'table') return;
        const link = document.createElement('a');
        link.className = 'turn-action-btn reply-export';
        link.href = '/api/chat/message/' + encodeURIComponent(id) + '/export?format=xlsx&block=' + index;
        link.title = 'دریافت اکسل';
        link.innerHTML = '<i class="bi bi-file-earmark-spreadsheet"></i><span>اکسل</span>';
        meta.append(link);
    });
}

function savedReplyBlocks(row) {
    const raw = row.querySelector('.turn-bubble')?.getAttribute('data-blocks');
    if (!raw || raw === 'null') return [];
    try {
        const parsed = JSON.parse(raw);
        return Array.isArray(parsed) ? parsed : [];
    } catch (e) {
        return [];
    }
}

function markSessionHasFile(sessionId) {
    const line = document.querySelector(`[data-session-row="${sessionId}"] .session-title-line`);
    if (!line || line.querySelector('.session-file-mark')) return;
    const icon = document.createElement('i');
    icon.className = 'bi bi-paperclip session-file-mark';
    icon.title = 'این گفتگو فایل پیوست دارد';
    line.append(icon);
}

function handleSseFrame(frameText, assistantUi, turnHasFile, onDelta, onError, onReplace) {
    const lines = frameText.split(/\r?\n/);
    let eventName = 'message';
    const dataLines = [];

    for (const line of lines) {
        if (line.startsWith('event:')) {
            eventName = line.substring(6).trim();
        } else if (line.startsWith('data:')) {
            dataLines.push(line.substring(5).trim());
        }
    }
    if (dataLines.length === 0) return;

    let payload;
    try {
        payload = JSON.parse(dataLines.join('\n'));
    } catch (e) {
        return;
    }

    if (eventName === 'meta') {
        if (payload.temporary) {
            return;
        }
        if (!currentSessionId && payload.sessionId) {
            currentSessionId = payload.sessionId;
            history.replaceState(null, '', `/chat/${selectedBotId}?sessionId=${payload.sessionId}`);
            insertNewSessionInSidebar(payload.sessionId, payload.sessionTitle);
        } else if (payload.sessionId) {
            // Refresh existing session timestamp in the sidebar and float to top of unpinned list
            const existingRow = document.querySelector(`[data-session-row="${payload.sessionId}"]`);
            if (existingRow) {
                const dateEl = existingRow.querySelector('.session-date-text');
                if (dateEl) dateEl.textContent = toShamsi(new Date());
                if (!existingRow.classList.contains('pinned') && existingRow.parentElement) {
                    const firstUnpinned = existingRow.parentElement.querySelector('.session-row:not(.pinned)');
                    if (firstUnpinned && firstUnpinned !== existingRow) {
                        existingRow.parentElement.insertBefore(existingRow, firstUnpinned);
                    }
                }
            }
        }
        if (turnHasFile && payload.sessionId) markSessionHasFile(payload.sessionId);
    } else if (eventName === 'citations') {
        if (canViewCitations) {
            populateCitationsBar(assistantUi.citationsBar, payload.citations);
        }
    } else if (eventName === 'blocks' && Array.isArray(payload.blocks)) {
        assistantUi.blocks = payload.complete ? payload.blocks : assistantUi.blocks.concat(payload.blocks);
        onDelta('');
    } else if (eventName === 'status' && payload.total) {
        // Transient like a retry: the first token of the answer replaces it.
        assistantUi.retrying = true;
        const progress = `در حال خواندن کل سند، بخش ${Number(payload.part).toLocaleString('fa-IR')} از ${Number(payload.total).toLocaleString('fa-IR')}…`;
        const hint = document.getElementById('streamingStatusHint');
        if (hint) hint.textContent = progress;
        assistantUi.bubble.textContent = progress;
    } else if (eventName === 'retry') {
        // Retry status is transient and must never become part of the assistant message.
        assistantUi.retrying = true;
        const hint = document.getElementById('streamingStatusHint');
        if (hint) hint.textContent = 'تلاش دوباره برای دریافت پاسخ…';
        assistantUi.bubble.textContent = 'در حال تلاش دوباره برای دریافت پاسخ…';
    } else if (eventName === 'token') {
        if (assistantUi.retrying) {
            assistantUi.retrying = false;
            setStreamingUiState(true);
        }
        if (payload.delta) onDelta(payload.delta);
    } else if (eventName === 'replace' && typeof payload.content === 'string') {
        if (onReplace) onReplace(payload.content);
    } else if (eventName === 'done' && payload.messageId) {
        // Export stays hidden until the answer is committed. A cancelled stream never reaches here.
        assistantUi.row.dataset.messageId = String(payload.messageId);
        mountReplyExports(assistantUi.row, assistantUi.blocks || []);
        window.PcbFeedback?.mount(assistantUi.row);
    } else if (eventName === 'error') {
        onError(payload.errorMessage || 'خطای ناشناخته');
    }
}

function handleSendOrStop() {
    if (activeAbortCtrl) {
        activeAbortCtrl.abort();
        return;
    }
    const input = document.getElementById('userInput');
    if (!input) return;
    const text = input.value.trim();
    if (!text) return;
    input.value = '';
    input.dispatchEvent(new Event('input'));
    startStreamRequest(text, false);
}

function regenerateLastReply() {
    if (activeAbortCtrl || !currentSessionId) return;
    let promptText = lastUserPromptText;
    if (!promptText) {
        const userRows = document.querySelectorAll('.turn-row[data-msg-role="USER"] .turn-bubble');
        if (userRows.length > 0) {
            promptText = userRows[userRows.length - 1].textContent.trim();
        }
    }
    startStreamRequest(promptText || 'ادامه بده', true);
}

function newSession(botId) {
    closeMobileDrawers();
    if (!currentSessionId && String(selectedBotId) === String(botId)) {
        document.getElementById('userInput')?.focus();
        return;
    }
    window.location.href = `/chat/${botId}`;
}

async function togglePinSession(btn) {
    const sessionId = btn.dataset.sessionid;
    try {
        const res = await fetch(`/api/chat/session/${sessionId}/pin`, {
            method: 'PATCH',
            headers: { [csrfHeader]: csrfToken }
        });
        if (res.ok) {
            const data = await res.json();
            const row = btn.closest('.session-row');
            const icon = btn.querySelector('i');
            const leadIcon = row?.querySelector('.session-link > i');
            btn.classList.toggle('pinned-on', data.pinned);
            row?.classList.toggle('pinned', data.pinned);
            if (icon) icon.className = data.pinned ? 'bi bi-pin-angle-fill' : 'bi bi-pin-angle';
            if (leadIcon) {
                leadIcon.className = data.pinned ? 'bi bi-pin-angle-fill' : 'bi bi-chat-text';
                leadIcon.style.color = data.pinned ? 'var(--brand)' : '';
            }
            if (data.pinned && row?.parentElement) {
                row.parentElement.prepend(row);
            }
            window.PcbUI.toast(data.pinned ? 'مکالمه سنجاق شد' : 'سنجاق مکالمه برداشته شد', 'success');
        }
    } catch (e) {}
}

function openRenameSessionDialog(btn) {
    document.getElementById('renameSessionId').value = btn.dataset.sessionid;
    document.getElementById('renameSessionTitleInput').value = btn.dataset.title || '';
    window.PcbUI.openDialog('renameSessionModal');
}

async function submitRenameSession(e) {
    e.preventDefault();
    const sessionId = document.getElementById('renameSessionId').value;
    const newTitle  = document.getElementById('renameSessionTitleInput').value.trim();
    if (!sessionId || !newTitle) return;

    try {
        const res = await fetch(`/api/chat/session/${sessionId}/rename`, {
            method: 'PATCH',
            headers: {
                'Content-Type': 'application/json',
                [csrfHeader]: csrfToken
            },
            body: JSON.stringify({ title: newTitle })
        });
        if (res.ok) {
            const titleEl = document.querySelector(`[data-session-title="${sessionId}"]`);
            if (titleEl) titleEl.textContent = newTitle;
            const editBtn = document.querySelector(`[data-session-row="${sessionId}"] [data-title]`);
            if (editBtn) editBtn.dataset.title = newTitle;
            window.PcbUI.closeDialog('renameSessionModal');
            window.PcbUI.toast('عنوان مکالمه تغییر کرد', 'success');
        }
    } catch (err) {
        window.PcbUI.toast('خطا در تغییر عنوان مکالمه', 'error');
    }
}

async function deleteSession(btn) {
    const sessionId = btn.dataset.sessionid;
    const botId     = btn.dataset.botid;
    const isActive  = btn.dataset.isactive === 'true' || String(currentSessionId) === String(sessionId);
    const confirmed = await window.PcbUI.confirm('آیا از حذف این مکالمه و تمام پیام‌های آن اطمینان دارید؟', {
        title: 'تأیید حذف مکالمه',
        confirmLabel: 'بله، حذف شود',
        danger: true
    });
    if (!confirmed) return;

    btn.disabled = true;
    try {
        const res = await fetch(`/api/chat/session/${sessionId}`, {
            method: 'DELETE',
            headers: { [csrfHeader]: csrfToken }
        });
        if (res.ok) {
            if (isActive) {
                window.location.href = `/chat/${botId}`;
            } else {
                btn.closest('.session-row')?.remove();
                window.PcbUI.toast('مکالمه با موفقیت حذف شد.', 'success');
            }
        } else {
            btn.disabled = false;
            window.PcbUI.toast('حذف مکالمه ممکن نشد (کد ' + res.status + ').', 'error');
        }
    } catch (e) {
        btn.disabled = false;
        window.PcbUI.toast('خطا در ارتباط با سرور هنگام حذف مکالمه.', 'error');
    }
}

document.addEventListener('DOMContentLoaded', () => {
    // Match live and restored user messages, including prompts beginning with Latin acronyms.
    document.querySelectorAll('.turn-row.user .turn-bubble').forEach((bubble) => {
        bubble.dir = window.PcbUI.textDirection(bubble.textContent);
    });

    // Hydrate server-rendered Markdown & RAG citation bars
    document.querySelectorAll('.turn-bubble[data-role="ASSISTANT"]').forEach((bubble) => {
        window.RichReply.restore(bubble);
    });
    document.querySelectorAll('.turn-row.ai[data-message-id]').forEach((row) => {
        mountReplyExports(row, savedReplyBlocks(row));
    });
    window.PcbFeedback?.start({
        enabled: canGiveFeedback,
        csrfToken,
        csrfHeader
    });
    document.querySelectorAll('[data-citations-json]').forEach((bar) => {
        try {
            const parsed = JSON.parse(bar.getAttribute('data-citations-json') || '[]');
            populateCitationsBar(bar, parsed);
        } catch (e) {}
    });

    scrollToBottom(true);
    window.PcbAttachments?.start({
        botId: selectedBotId,
        sessionId: activeSessionId,
        csrfToken,
        csrfHeader,
        canAttach: canAttachFile,
        canDownload: canDownloadAttachment,
        canDownloadImage: canDownloadImage,
        canViewThumbnail: canViewImageThumbnail,
        canViewOcr: canViewOcrText,
        maxBytes: attachmentMaxBytes,
        maxFiles: attachmentMaxFiles,
        extensions: attachmentExtensions
    });

    // Keep the latest reply visible as lazy widgets settle, unless the reader scrolls up.
    const area = document.getElementById('messagesArea');
    if (area) {
        let follow = true;
        area.addEventListener('scroll', () => {
            follow = area.scrollHeight - area.scrollTop - area.clientHeight < 80;
        }, {passive: true});
        new ResizeObserver(() => {
            if (follow) scrollToBottom(true);
        }).observe(document.getElementById('messagesInner'));
    }

    // Live filter for Chatbots sidebar
    const botSearch = document.getElementById('botSearchInput');
    if (botSearch) {
        botSearch.addEventListener('input', () => {
            const q = botSearch.value.trim().toLowerCase();
            const entries = document.querySelectorAll('#chatbotListContainer .bot-list-entry');
            let matches = 0;
            entries.forEach((entry) => {
                entry.hidden = !entry.textContent.toLowerCase().includes(q);
                if (!entry.hidden) matches++;
            });
            document.getElementById('botSearchEmpty').hidden = matches > 0;
        });
    }

    // Server-backed search for Sessions sidebar (searches both titles and message contents!)
    const sessionSearch = document.getElementById('sessionSearchInput');
    let sessionSearchTimer = null;
    if (sessionSearch && selectedBotId) {
        sessionSearch.addEventListener('input', () => {
            clearTimeout(sessionSearchTimer);
            const q = sessionSearch.value.trim();
            if (!q) {
                document.querySelectorAll('#sessionListContainer .session-row').forEach(r => r.style.display = '');
                return;
            }
            sessionSearchTimer = setTimeout(async () => {
                try {
                    const res = await fetch(`/api/chat/sessions/search?chatbotId=${selectedBotId}&q=${encodeURIComponent(q)}`);
                    if (!res.ok) return;
                    const matched = await res.json();
                    const matchedIds = new Set(matched.map(s => String(s.id)));
                    document.querySelectorAll('#sessionListContainer .session-row').forEach((row) => {
                        const id = row.getAttribute('data-session-row');
                        row.style.display = matchedIds.has(String(id)) ? '' : 'none';
                    });
                } catch (e) {}
            }, 180);
        });
    }

    // Composer wiring
    const input = document.getElementById('userInput');
    const sendStopBtn = document.getElementById('sendStopBtn');
    if (!input || !sendStopBtn) return;

    sendStopBtn.addEventListener('click', handleSendOrStop);
    const touchOnly = window.matchMedia('(hover: none) and (pointer: coarse)').matches;
    input.addEventListener('keydown', (e) => {
        // Touch keyboards have no Shift+Enter, so Enter starts a new line there and the button sends.
        if (e.key === 'Enter' && !e.shiftKey && !e.isComposing && !touchOnly) {
            e.preventDefault();
            if (!activeAbortCtrl) handleSendOrStop();
        }
    });
    input.addEventListener('input', () => {
        input.dir = input.value ? window.PcbUI.textDirection(input.value) : 'rtl';
        input.style.height = 'auto';
        input.style.height = Math.min(input.scrollHeight, 155) + 'px';
        updateSlashPromptPopup(input.value);
    });
    // Opening a conversation on a phone must not cover it with the keyboard.
    if (!touchOnly) input.focus();
});

// ── Phase 12: Temporary Chat, Slash Prompts, Folders, Custom Instructions ──

function toggleTemporaryChat() {
    if (activeAbortCtrl) return;
    temporaryChatMode = !temporaryChatMode;
    temporaryTurns = [];
    const btn = document.getElementById('tempChatToggleBtn');
    const banner = document.getElementById('tempChatBanner');
    if (btn) btn.classList.toggle('pcb-btn-primary', temporaryChatMode);
    if (banner) banner.hidden = !temporaryChatMode;
    if (temporaryChatMode) {
        currentSessionId = null;
        const inner = document.getElementById('messagesInner');
        if (inner) {
            inner.querySelectorAll('.turn-row').forEach(r => r.remove());
        }
        window.PcbUI.toast('حالت چت موقت فعال شد (بدون ذخیره در تاریخچه).', 'info');
    } else if (selectedBotId) {
        window.location.href = `/chat/${selectedBotId}`;
    }
}

async function ensureSlashPromptsLoaded() {
    if (cachedSlashPrompts !== null || !selectedBotId) return cachedSlashPrompts || [];
    try {
        const res = await fetch(`/api/chat/prompts?chatbotId=${encodeURIComponent(selectedBotId)}`);
        cachedSlashPrompts = res.ok ? await res.json() : [];
    } catch (e) {
        cachedSlashPrompts = [];
    }
    return cachedSlashPrompts;
}

async function updateSlashPromptPopup(rawValue) {
    const popup = document.getElementById('slashPromptPopup');
    const input = document.getElementById('userInput');
    if (!popup || !input) return;
    if (!rawValue || !rawValue.startsWith('/') || rawValue.includes('\n')) {
        popup.hidden = true;
        popup.replaceChildren();
        return;
    }
    const query = rawValue.substring(1).trim().toLowerCase();
    const items = await ensureSlashPromptsLoaded();
    const matched = items.filter(p =>
        !query
        || (p.slashKey || '').toLowerCase().includes(query)
        || (p.title || '').toLowerCase().includes(query)
    );
    if (matched.length === 0) {
        popup.hidden = true;
        popup.replaceChildren();
        return;
    }
    popup.hidden = false;
    popup.replaceChildren(...matched.slice(0, 8).map(item => {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'slash-prompt-item';
        const keyEl = document.createElement('strong');
        keyEl.textContent = '/' + item.slashKey;
        const titleEl = document.createElement('span');
        titleEl.textContent = item.title + (item.description ? ' — ' + item.description : '');
        btn.append(keyEl, titleEl);
        btn.addEventListener('click', () => {
            input.value = item.body;
            input.dispatchEvent(new Event('input'));
            popup.hidden = true;
            input.focus();
        });
        return btn;
    }));
}

function filterSessionsByFolder(btn) {
    activeFolderFilter = btn.dataset.folder || '';
    document.querySelectorAll('#folderFilterBar .folder-pill').forEach(p => {
        p.classList.toggle('active', (p.dataset.folder || '') === activeFolderFilter);
    });
    document.querySelectorAll('#sessionListContainer .session-row').forEach(row => {
        const rowFolder = row.getAttribute('data-folder') || '';
        row.style.display = (!activeFolderFilter || rowFolder === activeFolderFilter) ? '' : 'none';
    });
}

function openFolderSessionDialog(btn) {
    document.getElementById('folderSessionId').value = btn.dataset.sessionid || '';
    document.getElementById('folderSessionInput').value = btn.dataset.folder || '';
    window.PcbUI.openDialog('folderSessionModal');
}

async function submitFolderSession(e) {
    e.preventDefault();
    const sessionId = document.getElementById('folderSessionId').value;
    const folderName = document.getElementById('folderSessionInput').value.trim();
    if (!sessionId) return;
    try {
        const res = await fetch(`/api/chat/session/${sessionId}/folder`, {
            method: 'PATCH',
            headers: { 'Content-Type': 'application/json', [csrfHeader]: csrfToken },
            body: JSON.stringify({ folderName })
        });
        if (res.ok) {
            window.PcbUI.closeDialog('folderSessionModal');
            window.PcbUI.toast(folderName ? 'پوشه مکالمه ثبت شد.' : 'مکالمه از پوشه خارج شد.', 'success');
            window.location.reload();
        } else {
            window.PcbUI.toast('ذخیره پوشه با خطا مواجه شد.', 'error');
        }
    } catch (err) {
        window.PcbUI.toast('خطا در ارتباط با سرور.', 'error');
    }
}

function openCustomInstructionsDialog() {
    window.PcbUI.openDialog('customInstructionsModal');
}

async function submitCustomInstructions(e) {
    e.preventDefault();
    const instructions = document.getElementById('customInstructionsInput')?.value || '';
    try {
        const res = await fetch('/api/chat/preferences/instructions', {
            method: 'PATCH',
            headers: { 'Content-Type': 'application/json', [csrfHeader]: csrfToken },
            body: JSON.stringify({ instructions })
        });
        if (res.ok) {
            window.PcbUI.closeDialog('customInstructionsModal');
            window.PcbUI.toast('ترجیحات شخصی پاسخ‌گویی ذخیره شد.', 'success');
        } else {
            let errMsg = 'ذخیره ترجیحات ناموفق بود.';
            try {
                const payload = await res.json();
                if (payload && payload.error) errMsg = payload.error;
            } catch (_) {}
            window.PcbUI.toast(errMsg, 'error');
        }
    } catch (err) {
        window.PcbUI.toast('خطا در ارتباط با سرور.', 'error');
    }
}

window.PcbUI.actions({
    closeMobileDrawers,
    toggleDrawer: (button) => toggleDrawer(button.dataset.target),
    newSession: (button) => newSession(button.dataset.botid),
    togglePinSession,
    openRenameSessionDialog,
    openFolderSessionDialog,
    filterSessionsByFolder,
    toggleTemporaryChat,
    openCustomInstructionsDialog,
    deleteSession,
    fillStarterPrompt,
    regenerateLastReply,
    toggleThinkingMode,
    submitRenameSession: (form, event) => submitRenameSession(event),
    submitFolderSession: (form, event) => submitFolderSession(event),
    submitCustomInstructions: (form, event) => submitCustomInstructions(event)
});
