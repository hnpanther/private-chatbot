/** Sign-in page: password visibility button. */
document.getElementById('togglePasswordBtn')?.addEventListener('click', function () {
    const pwdInput = document.getElementById('password');
    const icon = document.getElementById('togglePasswordIcon');
    if (!pwdInput || !icon) return;
    const isPassword = pwdInput.type === 'password';
    pwdInput.type = isPassword ? 'text' : 'password';
    icon.className = isPassword ? 'bi bi-eye-slash' : 'bi bi-eye';
});
