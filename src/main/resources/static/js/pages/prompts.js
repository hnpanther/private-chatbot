/** Admin Slash-Command Prompt Library modal handlers. */
function openNewPromptModal() {
    document.getElementById('promptId').value = '';
    document.getElementById('promptSlashKey').value = '';
    document.getElementById('promptTitle').value = '';
    document.getElementById('promptDesc').value = '';
    document.getElementById('promptBody').value = '';
    document.getElementById('promptChatbotId').value = '';
    document.getElementById('promptDeptId').value = '';
    document.getElementById('promptEnabled').checked = true;
    document.getElementById('promptModalTitle').textContent = 'پرامپت آماده جدید';
    window.PcbUI.openDialog('promptModal');
}

function editPromptTemplate(btn) {
    document.getElementById('promptId').value = btn.dataset.id || '';
    document.getElementById('promptSlashKey').value = btn.dataset.slashkey || '';
    document.getElementById('promptTitle').value = btn.dataset.title || '';
    document.getElementById('promptDesc').value = btn.dataset.description || '';
    document.getElementById('promptBody').value = btn.dataset.body || '';
    document.getElementById('promptChatbotId').value = btn.dataset.chatbotid || '';
    document.getElementById('promptDeptId').value = btn.dataset.departmentid || '';
    document.getElementById('promptEnabled').checked = btn.dataset.enabled !== 'false';
    document.getElementById('promptModalTitle').textContent = 'ویرایش پرامپت آماده';
    window.PcbUI.openDialog('promptModal');
}

window.PcbUI.actions({
    openNewPromptModal,
    editPromptTemplate
});
