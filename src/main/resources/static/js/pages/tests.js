/** Admin Answer-Quality Test Questions modal and feedback-prefill handlers (Phase 16). */
function openNewTestQuestionModal() {
    document.getElementById('tqId').value = '';
    document.getElementById('tqQuestion').value = '';
    document.getElementById('tqSources').value = '';
    document.getElementById('tqFacts').value = '';
    document.getElementById('tqCategory').value = '';
    document.getElementById('tqNote').value = '';
    document.getElementById('tqNoAnswer').checked = false;
    document.getElementById('tqEnabled').checked = true;
    document.getElementById('tqModalTitle').textContent = 'سؤال آزمون جدید';
    window.PcbUI.openDialog('testQuestionModal');
}

function editTestQuestion(btn) {
    document.getElementById('tqId').value = btn.dataset.id || '';
    document.getElementById('tqQuestion').value = btn.dataset.question || '';
    document.getElementById('tqSources').value = btn.dataset.sources || '';
    document.getElementById('tqFacts').value = btn.dataset.facts || '';
    document.getElementById('tqCategory').value = btn.dataset.category || '';
    document.getElementById('tqNote').value = btn.dataset.note || '';
    document.getElementById('tqNoAnswer').checked = btn.dataset.noanswer === 'true';
    document.getElementById('tqEnabled').checked = btn.dataset.enabled !== 'false';
    document.getElementById('tqModalTitle').textContent = 'ویرایش سؤال آزمون';
    window.PcbUI.openDialog('testQuestionModal');
}

function openImportQuestionsModal() {
    window.PcbUI.openDialog('importQuestionsModal');
}

document.addEventListener('DOMContentLoaded', () => {
    // Auto-open prefilled question modal when arriving from /admin/feedback ("Add to test questions").
    const modal = document.getElementById('testQuestionModal');
    if (!modal) return;
    const preQ = (modal.dataset.prefillQuestion || '').trim();
    const preS = (modal.dataset.prefillSources || '').trim();
    if (preQ) {
        openNewTestQuestionModal();
        document.getElementById('tqQuestion').value = preQ;
        document.getElementById('tqSources').value = preS;
    }
});

window.PcbUI.actions({
    openNewTestQuestionModal,
    editTestQuestion,
    openImportQuestionsModal
});
