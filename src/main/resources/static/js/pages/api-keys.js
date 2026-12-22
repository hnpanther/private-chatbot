/** External API keys page: copies a newly issued key. */
async function copyIssuedKey() {
    const el = document.getElementById('oneTimeApiKeyText');
    if (!el) return;
    const ok = await window.PcbUI.copyToClipboard(el.textContent.trim());
    if (ok) {
        window.PcbUI.toast('کلید API در حافظه کپی شد', 'success');
    }
}

window.PcbUI.actions({ copyIssuedKey });
