/** Admin Policy Guardrails management dialog and live dry-run simulator. */
function openNewRuleModal() {
    document.getElementById('ruleId').value = '';
    document.getElementById('ruleName').value = '';
    document.getElementById('ruleDesc').value = '';
    document.getElementById('ruleAction').value = 'REFUSE';
    document.getElementById('ruleMode').value = 'OBSERVE';
    document.getElementById('ruleTarget').value = 'BOTH';
    document.getElementById('ruleDetector').value = 'NONE';
    document.getElementById('ruleKeywords').value = '';
    document.getElementById('ruleRegex').value = '';
    document.getElementById('ruleChatbotId').value = '';
    document.getElementById('ruleRoleId').value = '';
    document.getElementById('ruleMessage').value = '';
    document.getElementById('rulePriority').value = '100';
    document.getElementById('ruleEnabled').checked = true;
    document.getElementById('ruleModalTitle').textContent = 'قانون گاردریل جدید';
    window.PcbUI.openDialog('ruleModal');
}

function editGuardrailRule(btn) {
    document.getElementById('ruleId').value = btn.dataset.id || '';
    document.getElementById('ruleName').value = btn.dataset.name || '';
    document.getElementById('ruleDesc').value = btn.dataset.description || '';
    document.getElementById('ruleAction').value = btn.dataset.action || 'REFUSE';
    document.getElementById('ruleMode').value = btn.dataset.mode || 'OBSERVE';
    document.getElementById('ruleTarget').value = btn.dataset.target || 'BOTH';
    document.getElementById('ruleDetector').value = btn.dataset.detector || 'NONE';
    document.getElementById('ruleKeywords').value = btn.dataset.keywords || '';
    document.getElementById('ruleRegex').value = btn.dataset.regex || '';
    document.getElementById('ruleChatbotId').value = btn.dataset.chatbotid || '';
    document.getElementById('ruleRoleId').value = btn.dataset.roleid || '';
    document.getElementById('ruleMessage').value = btn.dataset.message || '';
    document.getElementById('rulePriority').value = btn.dataset.priority || '100';
    document.getElementById('ruleEnabled').checked = btn.dataset.enabled !== 'false';
    document.getElementById('ruleModalTitle').textContent = 'ویرایش قانون گاردریل';
    window.PcbUI.openDialog('ruleModal');
}

async function runGuardrailSimulation(btn) {
    const url = btn.dataset.url;
    const text = (document.getElementById('simSampleText')?.value || '').trim();
    const box = document.getElementById('simResultBox');
    if (!text) {
        window.PcbUI.toast('ابتدا یک متن آزمایشی وارد کنید.', 'warning');
        return;
    }
    const csrfToken = document.querySelector('meta[name="_csrf"]')?.content || '';
    const csrfHeader = document.querySelector('meta[name="_csrf_header"]')?.content || 'X-CSRF-TOKEN';
    btn.disabled = true;
    try {
        const res = await fetch(url, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json', [csrfHeader]: csrfToken },
            body: JSON.stringify({
                chatbotId: document.getElementById('simBotId')?.value || null,
                roleId: document.getElementById('simRoleId')?.value || null,
                direction: document.getElementById('simDirection')?.value || 'QUESTION',
                text
            })
        });
        if (!res.ok) {
            window.PcbUI.toast('اجرای شبیه‌ساز با خطا مواجه شد.', 'error');
            return;
        }
        const data = await res.json();
        box.hidden = false;
        box.replaceChildren();

        const summary = document.createElement('div');
        summary.style.cssText = 'display:flex;gap:0.5rem;align-items:center;flex-wrap:wrap;margin-bottom:0.55rem;';
        const badge = document.createElement('span');
        badge.className = 'pcb-badge ' + (data.blocked ? 'pcb-badge-danger' : (data.redacted ? 'pcb-badge-warning' : 'pcb-badge-success'));
        badge.textContent = 'نتیجه نهایی: ' + (data.effectiveActionFa || data.effectiveAction);
        summary.append(badge);
        if (data.forceSourceOnly) {
            const srcBadge = document.createElement('span');
            srcBadge.className = 'pcb-badge pcb-badge-info';
            srcBadge.textContent = 'الزام پاسخ فقط از اسناد';
            summary.append(srcBadge);
        }
        box.append(summary);

        const outLabel = document.createElement('div');
        outLabel.style.cssText = 'font-size:0.78rem;font-weight:700;color:var(--text-muted);margin-bottom:0.25rem;';
        outLabel.textContent = 'متن خروجی پس از اعمال قوانین فعال:';
        const outPre = document.createElement('div');
        outPre.style.cssText = 'padding:0.6rem;border-radius:var(--radius-sm);background:var(--bg-surface);border:1px solid var(--border-subtle);white-space:pre-wrap;font-size:0.86rem;';
        outPre.textContent = data.transformedText || '';
        box.append(outLabel, outPre);

        const matchTitle = document.createElement('div');
        matchTitle.style.cssText = 'font-size:0.78rem;font-weight:700;color:var(--text-muted);margin:0.6rem 0 0.25rem;';
        matchTitle.textContent = 'قوانین منطبق‌شده (' + (data.matches?.length || 0) + '):';
        box.append(matchTitle);

        if (!data.matches || data.matches.length === 0) {
            const none = document.createElement('div');
            none.style.cssText = 'font-size:0.8rem;color:var(--text-muted);';
            none.textContent = 'هیچ قانونی روی این متن فعال نشد.';
            box.append(none);
        } else {
            const ul = document.createElement('ul');
            ul.style.cssText = 'margin:0;padding-inline-start:1.2rem;font-size:0.82rem;';
            data.matches.forEach(m => {
                const li = document.createElement('li');
                li.textContent = `${m.ruleName} — ${m.actionFa} (${m.modeFa} · شناساگر: ${m.matchedBy})`;
                ul.append(li);
            });
            box.append(ul);
        }
    } catch (e) {
        window.PcbUI.toast('خطا در ارتباط با سرور هنگام شبیه‌سازی.', 'error');
    } finally {
        btn.disabled = false;
    }
}

window.PcbUI.actions({
    openNewRuleModal,
    editGuardrailRule,
    runGuardrailSimulation
});
