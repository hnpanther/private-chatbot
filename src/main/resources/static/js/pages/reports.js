/** Report list: tries the connection to the report database without leaving the page. */
async function checkConnection(form, event) {
    event.preventDefault();
    const state = document.getElementById('connectionState');
    const button = form.querySelector('button');
    button.disabled = true;
    state.style.color = '';
    state.textContent = 'در حال اتصال...';
    try {
        const res = await fetch(form.action, {method: 'POST', body: new FormData(form)});
        if (!res.ok) throw new Error();
        const reply = await res.json();
        state.textContent = reply.message;
        state.style.color = reply.ok ? 'var(--success)' : 'var(--danger)';
    } catch {
        state.textContent = 'درخواست انجام نشد. صفحه را تازه کنید.';
        state.style.color = 'var(--danger)';
    } finally {
        button.disabled = false;
    }
}

window.PcbUI.actions({ checkConnection });
