/** User management page: create/edit dialog, loginType password rules, and OTP mode controls. */
const contextPath = document.body.dataset.contextPath;
let isEditMode = false;

function syncOtpControls() {
    const loginType = document.getElementById('editLoginType')?.value || '0';
    const otpEnabled = document.getElementById('editOtpEnabled');
    const otpOptions = document.getElementById('otpModeOptions');
    const choiceSecond = document.getElementById('otpChoiceSecondStep');
    const choiceOnly = document.getElementById('otpChoiceOnly');
    const choiceOnlyLabel = document.getElementById('otpChoiceOnlyLabel');
    const hiddenMode = document.getElementById('editOtpMode');
    const warning = document.getElementById('otpAdWarning');
    if (!otpEnabled || !otpOptions || !hiddenMode) return;

    const mobileInput = document.getElementById('editMobile');
    const hasMobile = Boolean(mobileInput && mobileInput.value.trim().length > 0);
    if (!hasMobile) {
        otpEnabled.checked = false;
        otpEnabled.disabled = true;
    } else {
        otpEnabled.disabled = false;
    }

    const isAdOnly = loginType === '2';
    otpOptions.style.display = otpEnabled.checked ? '' : 'none';

    if (choiceOnly) {
        choiceOnly.disabled = isAdOnly;
        if (isAdOnly && choiceOnly.checked && choiceSecond) {
            choiceSecond.checked = true;
        }
    }
    if (choiceOnlyLabel) {
        choiceOnlyLabel.style.opacity = isAdOnly ? '0.5' : '1';
    }

    if (!otpEnabled.checked) {
        hiddenMode.value = 'NONE';
    } else if (choiceOnly?.checked && !isAdOnly) {
        hiddenMode.value = 'ONLY';
    } else {
        hiddenMode.value = 'SECOND_STEP';
    }

    if (warning) {
        if (!hasMobile) {
            warning.style.display = '';
            warning.textContent = 'برای فعال‌سازی کد یک‌بارمصرف (OTP)، ابتدا شماره تلفن همراه کاربر را وارد کنید.';
        } else if (isAdOnly && otpEnabled.checked) {
            warning.style.display = '';
            warning.textContent = 'برای حساب‌های «فقط Active Directory» فقط حالت تایید دومرحله‌ای مجاز است.';
        } else if (loginType === '0' && hiddenMode.value === 'ONLY') {
            warning.style.display = '';
            warning.textContent = 'توجه: ورود فقط با شماره همراه وضعیت فعال بودن حساب در Active Directory را بررسی نمی‌کند.';
        } else {
            warning.style.display = 'none';
            warning.textContent = '';
        }
    }

    if (mobileInput) {
        const needsMobile = otpEnabled.checked;
        mobileInput.required = needsMobile;
        if (needsMobile && !hasMobile) {
            mobileInput.setCustomValidity('برای فعال‌سازی OTP وارد کردن شماره تلفن همراه الزامی است.');
        } else {
            mobileInput.setCustomValidity('');
        }
    }
    syncPasswordRequirement(true);
}

document.getElementById('editMobile')?.addEventListener('input', syncOtpControls);

function syncPasswordRequirement(fromOtp) {
    const loginType = document.getElementById('editLoginType').value;
    const otpMode   = document.getElementById('editOtpMode')?.value || 'NONE';
    const pwdInput  = document.getElementById('editPassword');
    const pwdLabel  = document.getElementById('passwordLabel');
    const pwdHint   = document.getElementById('passwordHint');
    const isAdOnly  = loginType === '2';
    const isOtpOnly = otpMode === 'ONLY';

    if (isEditMode) {
        pwdInput.required = false;
        pwdLabel.textContent = isAdOnly ? 'رمز عبور داخلی (غیرفعال در حالت فقط AD)' : 'رمز عبور جدید';
        pwdInput.placeholder = 'خالی = بدون تغییر';
        pwdHint.style.display = '';
        pwdHint.textContent = isAdOnly
            ? 'این حساب فقط از طریق Active Directory احراز هویت می‌شود.'
            : 'در صورت عدم نیاز به تغییر رمز عبور، این فیلد را خالی بگذارید.';
    } else {
        const optional = isAdOnly || isOtpOnly;
        pwdInput.required = !optional;
        pwdLabel.textContent = optional ? 'رمز عبور داخلی (اختیاری)' : 'رمز عبور *';
        pwdInput.placeholder = isAdOnly
            ? 'بررسی رمز توسط Active Directory انجام می‌شود'
            : (isOtpOnly ? 'در حالت ورود با شماره همراه، رمز اختیاری است' : 'حداقل ۸ کاراکتر');
        pwdHint.style.display = optional ? '' : 'none';
        pwdHint.textContent = isAdOnly
            ? 'در حالت «فقط Active Directory» نیازی به تعیین رمز داخلی نیست.'
            : (isOtpOnly ? 'در حالت ورود مستقیم با تلفن همراه، تعیین رمز عبور اختیاری است.' : '');
    }
    if (fromOtp !== true) {
        syncOtpControls();
    }
}

function setOtpDialogState(mode) {
    const otpEnabled = document.getElementById('editOtpEnabled');
    const choiceSecond = document.getElementById('otpChoiceSecondStep');
    const choiceOnly = document.getElementById('otpChoiceOnly');
    if (!otpEnabled) return;
    if (mode === 'SECOND_STEP' || mode === 'ONLY') {
        otpEnabled.checked = true;
        if (mode === 'ONLY' && choiceOnly) {
            choiceOnly.checked = true;
        } else if (choiceSecond) {
            choiceSecond.checked = true;
        }
    } else {
        otpEnabled.checked = false;
        if (choiceSecond) choiceSecond.checked = true;
    }
    syncOtpControls();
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
    document.getElementById('editMobile').value = '';
    document.getElementById('editLoginType').value = '0';
    document.getElementById('editPassword').value = '';
    document.getElementById('editDailyLimit').value = '';
    document.getElementById('editMonthlyLimit').value = '';
    setOtpDialogState('NONE');
    document.querySelectorAll('.role-check').forEach(cb => cb.checked = false);
    document.querySelectorAll('.dept-check').forEach(cb => cb.checked = false);
    window.PcbUI.openDialog('userModal');
}

function editUser(btn) {
    isEditMode = true;
    const userId    = btn.dataset.id;
    const username  = btn.dataset.username;
    const loginType = btn.dataset.logintype || '0';
    const otpMode   = btn.dataset.otpmode || 'NONE';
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
    document.getElementById('editMobile').value    = btn.dataset.mobile   || '';
    document.getElementById('editLoginType').value = String(loginType);
    document.getElementById('editPassword').value  = '';
    document.getElementById('editDailyLimit').value = btn.dataset.dailylimit || '';
    document.getElementById('editMonthlyLimit').value = btn.dataset.monthlylimit || '';
    setOtpDialogState(otpMode);
    document.querySelectorAll('.role-check').forEach(cb => {
        cb.checked = roleIds.includes(String(cb.value));
    });
    document.querySelectorAll('.dept-check').forEach(cb => {
        cb.checked = deptIds.includes(String(cb.value));
    });
    window.PcbUI.openDialog('userModal');
}

function openImportUsersModal() {
    window.PcbUI.openDialog('importUsersModal');
}

window.PcbUI.actions({ openNewUserModal, openImportUsersModal, editUser, syncPasswordRequirement, syncOtpControls });
