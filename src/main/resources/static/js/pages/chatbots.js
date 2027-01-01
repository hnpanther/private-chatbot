/** Chatbot management page: create and edit dialog. */
function updateBotIconPreview(val) {
    const preview = document.getElementById('botIconPreview');
    if (!preview) return;
    const clean = (val || '').trim();
    preview.className = clean ? clean : 'bi bi-robot';
}

function toggleLlmFields(select) {
    const customFields  = document.getElementById('llmCustomFields');
    const apiKeyGroup   = document.getElementById('llmApiKeyGroup');
    const isGlobal = select.value === 'GLOBAL';
    const isOllama = select.value === 'OLLAMA';
    customFields.style.display = isGlobal ? 'none' : 'block';
    apiKeyGroup.style.display = isOllama ? 'none' : 'block';
}

/** An answer from documents needs the document search, so the search switch follows this one. */
function toggleDocumentsOnly() {
    const only = document.getElementById('botDocumentsOnly').checked;
    const rag = document.getElementById('botRagEnabled');
    document.getElementById('noAnswerGroup').style.display = only ? '' : 'none';
    if (only) rag.checked = true;
    rag.disabled = only;
}

function togglePublicFields() {
    const enabled = document.getElementById('botPublicAccess')?.checked;
    const fields = document.getElementById('publicAccessFields');
    const slugInput = document.getElementById('botPublicSlug');
    if (fields) fields.style.display = enabled ? '' : 'none';
    if (slugInput) slugInput.required = Boolean(enabled);
}

function resetModal() {
    document.getElementById('botId').value = '';
    document.getElementById('botName').value = '';
    document.getElementById('botDesc').value = '';
    document.getElementById('botSystemPrompt').value = '';
    document.getElementById('botIcon').value = '';
    document.getElementById('botRagKey').value = '';
    document.getElementById('botDeptId').value = '';
    document.getElementById('llmProviderSelect').value = 'GLOBAL';
    document.getElementById('botLlmBaseUrl').value = '';
    document.getElementById('botLlmApiKey').value = '';
    document.getElementById('botLlmModel').value = '';
    document.getElementById('botLlmMaxTokens').value = '';
    document.getElementById('botLlmContextTokens').value = '';
    document.getElementById('botLlmTemperature').value = '';
    document.getElementById('botLlmTopP').value = '';
    document.getElementById('botLlmFreqPenalty').value = '';
    document.getElementById('botLlmPresPenalty').value = '';
    document.getElementById('botRagEnabled').checked = true;
    document.getElementById('botDocumentsOnly').checked = false;
    document.getElementById('botNoAnswerMessage').value = '';
    toggleDocumentsOnly();
    document.getElementById('botThinkingEnabled').checked = true;
    document.getElementById('botDiagramsEnabled').checked = true;
    document.getElementById('botTablesEnabled').checked = true;
    document.getElementById('botChartsEnabled').checked = true;
    document.getElementById('botActive').checked = true;
    const pubCheck = document.getElementById('botPublicAccess');
    if (pubCheck) pubCheck.checked = false;
    const pubShow = document.getElementById('botPublicShowSources');
    if (pubShow) pubShow.checked = false;
    const pubSlug = document.getElementById('botPublicSlug');
    if (pubSlug) pubSlug.value = '';
    const pubSess = document.getElementById('botPublicSessionLimit');
    if (pubSess) pubSess.value = '';
    const pubDaily = document.getElementById('botPublicDailyLimit');
    if (pubDaily) pubDaily.value = '';
    const pubChars = document.getElementById('botPublicMaxChars');
    if (pubChars) pubChars.value = '';
    togglePublicFields();
    setAccess('', '', false, '', '[]');
    setDelegatedMode(false);
    updateBotIconPreview('');
    toggleLlmFields(document.getElementById('llmProviderSelect'));
}

// ── Searchable Multi-Select Manager Picker ──────────────────────────────────

/** Selected managers keyed by lowercase username so duplicates are prevented cleanly. */
const selectedManagers = new Map();
let managerSearchTimer = null;
let managerSearchSeq = 0;

/** Synchronizes the hidden newline-separated {@code managerNames} input with the selected chips. */
function syncManagersInput() {
    const hidden = document.getElementById('botManagers');
    if (!hidden) return;
    hidden.value = Array.from(selectedManagers.values()).map(m => m.username).join('\n');
}

/** Renders removable Persian RTL chips for every currently chosen chatbot manager. */
function renderPickedManagers() {
    const host = document.getElementById('pickedManagers');
    if (!host) return;
    host.replaceChildren();
    for (const [key, item] of selectedManagers.entries()) {
        const chip = document.createElement('span');
        chip.className = 'pcb-badge pcb-badge-brand manager-chip';

        const label = document.createElement('span');
        label.textContent = item.fullName && item.fullName !== item.username
            ? `${item.fullName} (${item.username})`
            : item.username;
        label.dir = 'auto';

        const removeBtn = document.createElement('button');
        removeBtn.type = 'button';
        removeBtn.className = 'manager-chip-remove';
        removeBtn.title = 'حذف از فهرست مدیران';
        removeBtn.setAttribute('aria-label', 'حذف ' + item.username);
        removeBtn.innerHTML = '<i class="bi bi-x"></i>';
        removeBtn.addEventListener('click', () => {
            selectedManagers.delete(key);
            syncManagersInput();
            renderPickedManagers();
        });

        chip.append(label, removeBtn);
        host.append(chip);
    }
}

/** Adds one manager entry to the selection if not already present. */
function addSelectedManager(username, fullName) {
    const clean = (username || '').trim();
    if (!clean) return;
    const key = clean.toLowerCase();
    if (!selectedManagers.has(key)) {
        selectedManagers.set(key, { username: clean, fullName: (fullName || '').trim() });
        syncManagersInput();
        renderPickedManagers();
    }
}

/** Closes and clears the manager search suggestions dropdown. */
function closeManagerPicker() {
    clearTimeout(managerSearchTimer);
    managerSearchSeq++;
    const list = document.getElementById('managerPickerList');
    if (!list) return;
    list.hidden = true;
    list.replaceChildren();
}

/** Fetches matching enabled users from {@code /admin/chatbots/manager-candidates}. */
async function searchManagerCandidates() {
    const input = document.getElementById('botManagerSearch');
    const list = document.getElementById('managerPickerList');
    if (!input || !list) return;
    const url = input.dataset.url;
    if (!url) return;

    const seq = ++managerSearchSeq;
    let rows = null;
    try {
        const res = await fetch(url + '?' + new URLSearchParams({ q: input.value.trim() }));
        if (res.ok && !res.redirected) {
            rows = await res.json();
        }
    } catch (err) {
        /* Error notice rendered below. */
    }
    if (seq !== managerSearchSeq) return;

    list.hidden = false;
    if (rows === null) {
        const note = document.createElement('div');
        note.className = 'picker-note';
        note.textContent = 'جستجو انجام نشد. لطفاً صفحه را تازه کنید.';
        list.replaceChildren(note);
        return;
    }
    if (!rows.length) {
        const note = document.createElement('div');
        note.className = 'picker-note';
        note.textContent = 'کاربر فعالی با این مشخصات پیدا نشد.';
        list.replaceChildren(note);
        return;
    }

    list.replaceChildren(...rows.map(person => {
        const alreadyPicked = selectedManagers.has((person.username || '').toLowerCase());
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'picker-item' + (alreadyPicked ? ' picker-item-picked' : '');
        btn.disabled = alreadyPicked;

        const title = document.createElement('strong');
        title.dir = 'auto';
        title.textContent = person.fullName || person.username;

        const detailParts = [person.username];
        if (person.mobile) detailParts.push(person.mobile);
        if (person.departments) detailParts.push(person.departments);
        if (alreadyPicked) detailParts.push('انتخاب‌شده');

        const detail = document.createElement('span');
        detail.dir = 'auto';
        detail.textContent = detailParts.join(' · ');

        btn.append(title, detail);
        btn.addEventListener('click', () => {
            addSelectedManager(person.username, person.fullName);
            input.value = '';
            closeManagerPicker();
            input.focus();
        });
        return btn;
    }));
}

/** Wires search, focus, keyboard navigation, and outside-click closing for the manager picker. */
function initManagerPicker() {
    const input = document.getElementById('botManagerSearch');
    const list = document.getElementById('managerPickerList');
    if (!input || !list) return;

    input.addEventListener('focus', () => {
        if (list.hidden) searchManagerCandidates();
    });
    input.addEventListener('input', () => {
        clearTimeout(managerSearchTimer);
        managerSearchTimer = setTimeout(searchManagerCandidates, 200);
    });
    input.addEventListener('keydown', event => {
        const items = list.querySelectorAll('.picker-item:not(:disabled)');
        if (event.key === 'ArrowDown' && items.length) {
            event.preventDefault();
            items[0].focus();
        } else if (event.key === 'Enter') {
            event.preventDefault();
            if (items.length === 1) items[0].click();
        } else if (event.key === 'Escape') {
            closeManagerPicker();
        }
    });
    list.addEventListener('keydown', event => {
        if (event.key === 'Escape') {
            closeManagerPicker();
            input.focus();
            return;
        }
        const step = { ArrowDown: 'nextElementSibling', ArrowUp: 'previousElementSibling' }[event.key];
        if (!step) return;
        event.preventDefault();
        let next = document.activeElement[step];
        while (next && next.disabled) next = next[step];
        (next || input).focus();
    });
    input.parentElement.addEventListener('focusout', event => {
        if (event.relatedTarget && !list.contains(event.relatedTarget) && event.relatedTarget !== input) {
            closeManagerPicker();
        }
    });
}

document.addEventListener('DOMContentLoaded', initManagerPicker);

/** Further departments, managers and requests. The section exists only for the full administrator. */
function setAccess(further, managers, registration, regTitle = '', managerItemsJson = '[]') {
    if (!document.getElementById('botAccessGroup')) return;
    const ids = further.split(',');
    document.querySelectorAll('.bot-further-check').forEach(box => { box.checked = ids.includes(box.value); });

    selectedManagers.clear();
    let parsedItems = [];
    try {
        const raw = JSON.parse(managerItemsJson || '[]');
        if (Array.isArray(raw)) parsedItems = raw;
    } catch (e) {
        parsedItems = [];
    }
    if (parsedItems.length > 0) {
        parsedItems.forEach(item => addSelectedManager(item.username, item.fullName));
    } else if (managers) {
        managers.split(',').forEach(u => addSelectedManager(u, ''));
    }
    syncManagersInput();
    renderPickedManagers();
    const searchInput = document.getElementById('botManagerSearch');
    if (searchInput) searchInput.value = '';
    closeManagerPicker();

    document.getElementById('botRegistrationOpen').checked = registration;
    const titleInput = document.getElementById('botRegistrationDisplayTitle');
    if (titleInput) titleInput.value = regTitle || '';
}

function setDelegatedMode(restricted) {
    document.getElementById('delegatedBotNotice').style.display = restricted ? 'flex' : 'none';
    document.getElementById('botName').readOnly = restricted;
    document.getElementById('botDeptId').disabled = restricted;
    document.getElementById('botRagKeyGroup').style.display = restricted ? 'none' : '';
    document.getElementById('llmProviderGroup').style.display = restricted ? 'none' : '';
    document.getElementById('llmSamplingGroup').style.display = restricted ? 'none' : '';
    document.getElementById('documentsOnlyGroup').style.display = restricted ? 'none' : '';
    const pubGroup = document.getElementById('publicAccessGroup');
    if (pubGroup) pubGroup.style.display = restricted ? 'none' : '';
    if (restricted) {
        document.getElementById('llmCustomFields').style.display = 'none';
    }
}

function openNewBotModal() {
    resetModal();
    document.getElementById('botModalTitle').textContent = 'ساخت چت‌بات جدید';
    window.PcbUI.openDialog('botModal');
}

function editBot(btn) {
    resetModal();
    document.getElementById('botId').value              = btn.dataset.id || '';
    document.getElementById('botName').value            = btn.dataset.name || '';
    document.getElementById('botDesc').value            = btn.dataset.description || '';
    document.getElementById('botSystemPrompt').value    = btn.dataset.systemprompt || '';
    document.getElementById('botIcon').value            = btn.dataset.icon || '';
    document.getElementById('botRagKey').value          = btn.dataset.ragfilterkey || '';
    document.getElementById('botLlmBaseUrl').value      = btn.dataset.llmbaseurl || '';
    document.getElementById('botLlmModel').value        = btn.dataset.llmmodel || '';
    document.getElementById('botLlmMaxTokens').value    = btn.dataset.llmmaxtokens || '';
    document.getElementById('botLlmContextTokens').value = btn.dataset.llmcontexttokens || '';
    document.getElementById('botLlmTemperature').value  = btn.dataset.llmtemperature || '';
    document.getElementById('botLlmTopP').value         = btn.dataset.llmtopp || '';
    document.getElementById('botLlmFreqPenalty').value  = btn.dataset.llmfreqpenalty || '';
    document.getElementById('botLlmPresPenalty').value  = btn.dataset.llmprespenalty || '';
    document.getElementById('botRagEnabled').checked    = btn.dataset.ragenabled !== 'false';
    document.getElementById('botDocumentsOnly').checked = btn.dataset.documentsonly === 'true';
    document.getElementById('botNoAnswerMessage').value = btn.dataset.noanswermessage || '';
    toggleDocumentsOnly();
    document.getElementById('botThinkingEnabled').checked = btn.dataset.thinkingenabled !== 'false';
    document.getElementById('botDiagramsEnabled').checked = btn.dataset.diagrams !== 'false';
    document.getElementById('botTablesEnabled').checked = btn.dataset.tables !== 'false';
    document.getElementById('botChartsEnabled').checked = btn.dataset.charts !== 'false';
    document.getElementById('botActive').checked        = btn.dataset.active === 'true';
    const pubCheck = document.getElementById('botPublicAccess');
    if (pubCheck) pubCheck.checked = btn.dataset.publicaccess === 'true';
    const pubShow = document.getElementById('botPublicShowSources');
    if (pubShow) pubShow.checked = btn.dataset.publicshowsources === 'true';
    const pubSlug = document.getElementById('botPublicSlug');
    if (pubSlug) pubSlug.value = btn.dataset.publicslug || '';
    const pubSess = document.getElementById('botPublicSessionLimit');
    if (pubSess) pubSess.value = btn.dataset.publicsessionlimit || '';
    const pubDaily = document.getElementById('botPublicDailyLimit');
    if (pubDaily) pubDaily.value = btn.dataset.publicdailylimit || '';
    const pubChars = document.getElementById('botPublicMaxChars');
    if (pubChars) pubChars.value = btn.dataset.publicmaxchars || '';
    togglePublicFields();
    setAccess(
        btn.dataset.further || '',
        btn.dataset.managers || '',
        btn.dataset.registration === 'true',
        btn.dataset.regtitle || '',
        btn.dataset.manageritems || '[]'
    );

    updateBotIconPreview(btn.dataset.icon || '');
    document.getElementById('botDeptId').value = btn.dataset.departmentid || '';

    const llmSelect = document.getElementById('llmProviderSelect');
    llmSelect.value = btn.dataset.llmprovider || 'GLOBAL';
    toggleLlmFields(llmSelect);
    setDelegatedMode(btn.dataset.restricted === 'true');

    document.getElementById('botLlmApiKey').placeholder = 'خالی بگذارید تا کلید فعلی حفظ شود';
    document.getElementById('botModalTitle').textContent = 'ویرایش چت‌بات';
    window.PcbUI.openDialog('botModal');
}

window.PcbUI.actions({
    openNewBotModal,
    editBot,
    toggleLlmFields,
    toggleDocumentsOnly,
    togglePublicFields,
    updateBotIconPreview: (input) => updateBotIconPreview(input.value)
});
