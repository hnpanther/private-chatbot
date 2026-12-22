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
    const penaltyFields = document.getElementById('llmPenaltyFields');
    const isGlobal = select.value === 'GLOBAL';
    const isOllama = select.value === 'OLLAMA';
    customFields.style.display = isGlobal ? 'none' : 'block';
    apiKeyGroup.style.display = isOllama ? 'none' : 'block';
    if (penaltyFields) {
        penaltyFields.style.display = isOllama ? 'none' : '';
    }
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
    document.getElementById('botLlmTemperature').value = '';
    document.getElementById('botLlmTopP').value = '';
    document.getElementById('botLlmFreqPenalty').value = '';
    document.getElementById('botLlmPresPenalty').value = '';
    document.getElementById('botRagEnabled').checked = true;
    document.getElementById('botThinkingEnabled').checked = true;
    document.getElementById('botDiagramsEnabled').checked = true;
    document.getElementById('botTablesEnabled').checked = true;
    document.getElementById('botChartsEnabled').checked = true;
    document.getElementById('botActive').checked = true;
    setDelegatedMode(false);
    updateBotIconPreview('');
    toggleLlmFields(document.getElementById('llmProviderSelect'));
}

function setDelegatedMode(restricted) {
    document.getElementById('delegatedBotNotice').style.display = restricted ? 'flex' : 'none';
    document.getElementById('botName').readOnly = restricted;
    document.getElementById('botDeptId').disabled = restricted;
    document.getElementById('botRagKeyGroup').style.display = restricted ? 'none' : '';
    document.getElementById('llmProviderGroup').style.display = restricted ? 'none' : '';
    document.getElementById('llmSamplingGroup').style.display = restricted ? 'none' : '';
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
    document.getElementById('botLlmTemperature').value  = btn.dataset.llmtemperature || '';
    document.getElementById('botLlmTopP').value         = btn.dataset.llmtopp || '';
    document.getElementById('botLlmFreqPenalty').value  = btn.dataset.llmfreqpenalty || '';
    document.getElementById('botLlmPresPenalty').value  = btn.dataset.llmprespenalty || '';
    document.getElementById('botRagEnabled').checked    = btn.dataset.ragenabled !== 'false';
    document.getElementById('botThinkingEnabled').checked = btn.dataset.thinkingenabled !== 'false';
    document.getElementById('botDiagramsEnabled').checked = btn.dataset.diagrams !== 'false';
    document.getElementById('botTablesEnabled').checked = btn.dataset.tables !== 'false';
    document.getElementById('botChartsEnabled').checked = btn.dataset.charts !== 'false';
    document.getElementById('botActive').checked        = btn.dataset.active === 'true';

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

document.addEventListener('DOMContentLoaded', () => {
    window.PcbUI.bindTableSearch('botTableSearchInput', 'chatbotsTable');
});

window.PcbUI.actions({
    openNewBotModal,
    editBot,
    toggleLlmFields,
    updateBotIconPreview: (input) => updateBotIconPreview(input.value)
});
