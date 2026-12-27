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
    setAccess('', '', false);
    setDelegatedMode(false);
    updateBotIconPreview('');
    toggleLlmFields(document.getElementById('llmProviderSelect'));
}

/** Further departments, managers and requests. The section exists only for the full administrator. */
function setAccess(further, managers, registration, regTitle = '') {
    if (!document.getElementById('botAccessGroup')) return;
    const ids = further.split(',');
    document.querySelectorAll('.bot-further-check').forEach(box => { box.checked = ids.includes(box.value); });
    document.getElementById('botManagers').value = managers.split(',').join('\n');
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
    setAccess(btn.dataset.further || '', btn.dataset.managers || '', btn.dataset.registration === 'true', btn.dataset.regtitle || '');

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
