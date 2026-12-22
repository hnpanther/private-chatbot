/** Access groups page: clone and edit dialogs. */
function openCloneRoleDialog(btn) {
    document.getElementById('cloneSourceRoleId').value = btn.dataset.id;
    document.getElementById('cloneSourceLabel').textContent = btn.dataset.label || '';
    document.getElementById('cloneDisplayName').value = (btn.dataset.label || '') + ' (سفارشی)';
    document.getElementById('cloneCustomCode').value = '';
    document.getElementById('cloneDescription').value = '';
    window.PcbUI.openDialog('cloneRoleModal');
}

function openNewRoleDialog() {
    document.getElementById('roleId').value = '';
    document.getElementById('roleDisplayName').value = '';
    document.getElementById('roleDisplayName').disabled = false;
    document.getElementById('roleCustomCode').value = '';
    document.getElementById('roleCodeFieldWrap').style.display = '';
    document.getElementById('roleDescription').value = '';
    document.getElementById('roleDailyLimit').value = '';
    document.getElementById('roleMonthlyLimit').value = '';
    document.getElementById('roleAttachmentMax').value = '';
    document.getElementById('fixedRoleNotice').style.display = 'none';
    document.getElementById('permissionsMatrixSection').style.opacity = '1';
    document.getElementById('permissionsMatrixSection').style.pointerEvents = 'auto';

    document.querySelectorAll('.role-perm-check').forEach(cb => {
        cb.checked = cb.value === 'CHAT_USE' || cb.value === 'CHAT_FEEDBACK';
        cb.onchange = syncAttachmentPolicy;
    });
    document.querySelectorAll('.role-format-check').forEach(cb => { cb.checked = false; });
    applyBotGrantChecks('');
    setBotGrantSectionVisible(true);
    syncAttachmentPolicy();
    document.getElementById('roleModalTitle').textContent = 'ساخت گروه سفارشی جدید';
    window.PcbUI.openDialog('editRoleModal');
}

function openEditRoleDialog(btn) {
    const d = btn.dataset;
    const isSystem = d.system === 'true';
    const perms = d.perms ? d.perms.replace(/[\[\] ]/g, '').split(',').filter(Boolean) : [];

    document.getElementById('roleId').value = d.id || '';
    document.getElementById('roleDisplayName').value = d.displayname || '';
    document.getElementById('roleDisplayName').disabled = isSystem;
    document.getElementById('roleCodeFieldWrap').style.display = 'none';
    document.getElementById('roleDescription').value = d.desc || '';
    document.getElementById('roleDailyLimit').value = d.dailylimit || '';
    document.getElementById('roleMonthlyLimit').value = d.monthlylimit || '';
    document.getElementById('roleAttachmentMax').value = d.attachmb || '';
    const formats = d.formats ? d.formats.replace(/[\[\] ]/g, '').split(',').filter(Boolean) : [];
    document.getElementById('fixedRoleNotice').style.display = isSystem ? 'flex' : 'none';

    document.querySelectorAll('.role-perm-check').forEach(cb => {
        cb.checked = perms.includes(cb.value);
        cb.onchange = syncAttachmentPolicy;
    });
    document.querySelectorAll('.role-format-check').forEach(cb => {
        const image = cb.value === 'PNG' || cb.value === 'JPEG';
        const granted = image ? perms.includes('CHAT_ATTACH_IMAGE') : perms.includes('CHAT_ATTACH_FILE');
        cb.checked = formats.length === 0 ? granted : formats.includes(cb.value);
    });
    syncAttachmentPolicy();
    applyBotGrantChecks(d.botgrants || '');
    setBotGrantSectionVisible(d.name !== 'ROLE_ADMIN');
    document.getElementById('permissionsMatrixSection').style.opacity = isSystem ? '0.55' : '1';
    document.getElementById('permissionsMatrixSection').style.pointerEvents = isSystem ? 'none' : 'auto';

    document.getElementById('roleModalTitle').textContent = isSystem
        ? 'تنظیم سهمیه توکن گروه پیش‌فرض: ' + (d.displayname || '')
        : 'ویرایش گروه سفارشی: ' + (d.displayname || '');
    window.PcbUI.openDialog('editRoleModal');
}

// Parse compact "botId:RSA;..." dataset string and apply per-chatbot checkboxes
function applyBotGrantChecks(encoded) {
    const map = {};
    if (encoded) {
        encoded.split(';').filter(Boolean).forEach(part => {
            const idx = part.indexOf(':');
            if (idx > 0) {
                map[part.substring(0, idx)] = part.substring(idx + 1);
            }
        });
    }
    document.querySelectorAll('.bot-grant-rag').forEach(cb => {
        cb.checked = !!(map[cb.value] && map[cb.value].includes('R'));
    });
    document.querySelectorAll('.bot-grant-settings').forEach(cb => {
        cb.checked = !!(map[cb.value] && map[cb.value].includes('S'));
    });
    document.querySelectorAll('.bot-grant-audit').forEach(cb => {
        cb.checked = !!(map[cb.value] && map[cb.value].includes('A'));
    });
}

function setBotGrantSectionVisible(visible) {
    const sec = document.getElementById('chatbotDelegationSection');
    if (sec) {
        sec.style.display = visible ? '' : 'none';
    }
}

function syncAttachmentPolicy() {
    const checks = Array.from(document.querySelectorAll('.role-perm-check'));
    const files = checks.some(cb => cb.value === 'CHAT_ATTACH_FILE' && cb.checked);
    const images = checks.some(cb => cb.value === 'CHAT_ATTACH_IMAGE' && cb.checked);
    const section = document.getElementById('attachmentPolicySection');
    section.style.display = (files || images) ? '' : 'none';
    section.querySelectorAll('input').forEach(input => {
        if (input.classList.contains('role-format-check')) {
            const image = input.value === 'PNG' || input.value === 'JPEG';
            input.disabled = image ? !images : !files;
            if (input.disabled) input.checked = false;
            return;
        }
        input.disabled = !(files || images);
    });
}

window.PcbUI.actions({ openNewRoleDialog, openCloneRoleDialog, openEditRoleDialog });
