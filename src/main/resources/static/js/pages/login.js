/** Sign-in page: password visibility toggle and optional mobile-OTP tab switch. */
document.getElementById('togglePasswordBtn')?.addEventListener('click', function () {
    const pwdInput = document.getElementById('password');
    const icon = document.getElementById('togglePasswordIcon');
    if (!pwdInput || !icon) return;
    const isPassword = pwdInput.type === 'password';
    pwdInput.type = isPassword ? 'text' : 'password';
    icon.className = isPassword ? 'bi bi-eye-slash' : 'bi bi-eye';
});

const tabPasswordBtn = document.getElementById('tabPasswordBtn');
const tabMobileBtn = document.getElementById('tabMobileBtn');
const passwordForm = document.getElementById('passwordLoginForm');
const mobileForm = document.getElementById('mobileLoginForm');

function switchLoginTab(mode) {
    if (!passwordForm || !mobileForm || !tabPasswordBtn || !tabMobileBtn) return;
    const isMobile = mode === 'mobile';
    passwordForm.style.display = isMobile ? 'none' : '';
    mobileForm.style.display = isMobile ? '' : 'none';
    tabPasswordBtn.className = isMobile ? 'pcb-btn pcb-btn-ghost pcb-btn-sm' : 'pcb-btn pcb-btn-primary pcb-btn-sm';
    tabMobileBtn.className = isMobile ? 'pcb-btn pcb-btn-primary pcb-btn-sm' : 'pcb-btn pcb-btn-ghost pcb-btn-sm';
    if (isMobile) {
        document.getElementById('mobileInput')?.focus();
    } else {
        document.getElementById('username')?.focus();
    }
}

tabPasswordBtn?.addEventListener('click', () => switchLoginTab('password'));
tabMobileBtn?.addEventListener('click', () => switchLoginTab('mobile'));
