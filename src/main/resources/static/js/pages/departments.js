/** Department management page: create and edit dialog. */
function syncParentOptions(editingId) {
    const select = document.getElementById('deptParentId');
    if (!select) return;
    Array.from(select.options).forEach(opt => {
        opt.disabled = Boolean(editingId && String(opt.value) === String(editingId));
    });
}

function openNewDeptModal() {
    document.getElementById('deptId').value = '';
    document.getElementById('deptName').value = '';
    document.getElementById('deptNameEn').value = '';
    document.getElementById('deptReportCode').value = '';
    document.getElementById('deptDesc').value = '';
    document.getElementById('deptParentId').value = '';
    document.getElementById('deptActive').checked = true;
    syncParentOptions(null);
    document.getElementById('deptModalTitle').textContent = 'تعریف واحد جدید';
    window.PcbUI.openDialog('deptModal');
}

function editDeptFromBtn(btn) {
    const d = btn.dataset;
    document.getElementById('deptId').value = d.id || '';
    document.getElementById('deptName').value = d.name || '';
    document.getElementById('deptNameEn').value = (d.nameen && d.nameen !== 'null') ? d.nameen : '';
    document.getElementById('deptReportCode').value = d.reportcode || '';
    document.getElementById('deptDesc').value = (d.desc && d.desc !== 'null') ? d.desc : '';
    syncParentOptions(d.id);
    document.getElementById('deptParentId').value = d.parentid || '';
    document.getElementById('deptActive').checked = d.active === 'true';
    document.getElementById('deptModalTitle').textContent = 'ویرایش واحد سازمانی';
    window.PcbUI.openDialog('deptModal');
}

window.PcbUI.actions({ openNewDeptModal, editDeptFromBtn });
