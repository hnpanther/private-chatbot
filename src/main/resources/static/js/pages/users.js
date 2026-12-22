/** User management page: create and edit dialog. */
const contextPath = document.body.dataset.contextPath;
let isEditMode = false;

function syncPasswordRequirement() {
    const loginType = document.getElementById('editLoginType').value;
    const pwdInput  = document.getElementById('editPassword');
    const pwdLabel  = document.getElementById('passwordLabel');
    const pwdHint   = document.getElementById('passwordHint');
    const isAdOnly  = loginType === '2';

    if (isEditMode) {
        pwdInput.required = false;
        pwdLabel.textContent = isAdOnly ? 'رمز عبور داخلی (غیرفعال در حالت فقط AD)' : 'رمز عبور جدید';
        pwdInput.placeholder = 'خالی = بدون تغییر';
        pwdHint.style.display = '';
        pwdHint.textContent = isAdOnly
            ? 'این حساب فقط از طریق Active Directory احراز هویت می‌شود.'
            : 'در صورت عدم نیاز به تغییر رمز عبور، این فیلد را خالی بگذارید.';
    } else {
        pwdInput.required = !isAdOnly;
        pwdLabel.textContent = isAdOnly ? 'رمز عبور داخلی (اختیاری)' : 'رمز عبور *';
        pwdInput.placeholder = isAdOnly ? 'بررسی رمز توسط Active Directory انجام می‌شود' : 'حداقل ۶ کاراکتر';
        pwdHint.style.display = isAdOnly ? '' : 'none';
        pwdHint.textContent = isAdOnly ? 'در حالت «فقط Active Directory» نیازی به تعیین رمز داخلی نیست.' : '';
    }
}

function openNewUserModal() {
    isEditMode = false;
    document.getElementById('userModalTitle').textContent = 'افزودن کاربر جدید';
    document.getElementById('userModalForm').action = contextPath + 'admin/users/create';
    document.getElementById('usernameSection').style.display = '';
    document.getElementById('editUsername').required = true;
    document.getElementById('editUsername').value = '';
    document.getElementById('usernameDisplay').style.display = 'none';
    document.getElementById('editFullName').value = '';
    document.getElementById('editEmail').value = '';
    document.getElementById('editLoginType').value = '0';
    document.getElementById('editPassword').value = '';
    document.getElementById('editDailyLimit').value = '';
    document.getElementById('editMonthlyLimit').value = '';
    syncPasswordRequirement();
    document.querySelectorAll('.role-check').forEach(cb => cb.checked = false);
    document.querySelectorAll('.dept-check').forEach(cb => cb.checked = false);
    window.PcbUI.openDialog('userModal');
}

function editUser(btn) {
    isEditMode = true;
    const userId    = btn.dataset.id;
    const username  = btn.dataset.username;
    const loginType = btn.dataset.logintype || '0';
    const roleIds   = btn.dataset.roleids ? btn.dataset.roleids.replace(/[\[\] ]/g, '').split(',').filter(Boolean) : [];
    const deptIds   = btn.dataset.deptids ? btn.dataset.deptids.replace(/[\[\] ]/g, '').split(',').filter(Boolean) : [];

    document.getElementById('userModalTitle').textContent = 'ویرایش کاربر';
    document.getElementById('userModalForm').action = contextPath + 'admin/users/' + userId + '/update';
    document.getElementById('usernameSection').style.display = 'none';
    document.getElementById('editUsername').required = false;
    document.getElementById('usernameDisplay').style.display = '';
    document.getElementById('usernameDisplayText').textContent = username;
    document.getElementById('editFullName').value  = btn.dataset.fullname || '';
    document.getElementById('editEmail').value     = btn.dataset.email    || '';
    document.getElementById('editLoginType').value = String(loginType);
    document.getElementById('editPassword').value  = '';
    document.getElementById('editDailyLimit').value = btn.dataset.dailylimit || '';
    document.getElementById('editMonthlyLimit').value = btn.dataset.monthlylimit || '';
    syncPasswordRequirement();
    document.querySelectorAll('.role-check').forEach(cb => {
        cb.checked = roleIds.includes(String(cb.value));
    });
    document.querySelectorAll('.dept-check').forEach(cb => {
        cb.checked = deptIds.includes(String(cb.value));
    });
    window.PcbUI.openDialog('userModal');
}

document.addEventListener('DOMContentLoaded', () => {
    window.PcbUI.bindTableSearch('userSearchInput', 'usersTable');
});

window.PcbUI.actions({ openNewUserModal, editUser, syncPasswordRequirement });
