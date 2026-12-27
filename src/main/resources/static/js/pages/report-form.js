/**
 * Report form: keeps one settings card and one trial field per :placeholder of the SQL text.
 * The server parses the text again and decides, so this scan only has to be good enough for editing.
 */
(function () {
    const form = document.getElementById('reportForm');
    const sql = document.getElementById('reportSql');
    const cards = document.getElementById('parameterCards');
    const trialFields = document.getElementById('trialValues');
    const serverParameters = (form.dataset.serverParameters || '').split(',');
    /** Settings by placeholder name. A name that disappears while typing keeps its settings. */
    const settings = new Map();

    /** Reasonable first settings for common names, which the administrator can change. */
    function guess(name) {
        const date = /date|time|_at$/.test(name);
        const until = date && /^(to|until|end)/.test(name);
        return {
            name,
            label: until ? 'تا تاریخ' : date && /^(from|start)/.test(name) ? 'از تاریخ' : '',
            type: until ? 'DATE_UNTIL' : date ? 'DATE' : 'TEXT',
            required: date,
            // IN (:name) is the form that needs several values.
            multiple: !date && new RegExp(`\\bin\\s*\\(\\s*:${name}\\b`, 'i').test(sql.value),
            allowed: [],
            hint: ''
        };
    }

    function placeholders() {
        const text = sql.value.replace(/'(?:[^']|'')*'|"[^"]*"|`[^`]*`/g, '').replace(/::/g, ' ');
        return [...new Set([...text.matchAll(/:([a-z_][a-z0-9_]*)/gi)].map((m) => m[1].toLowerCase()))];
    }

    function readCard(card) {
        const part = (name) => card.querySelector(`[data-part="${name}"]`);
        const name = card.dataset.name;
        settings.set(name, {
            name,
            label: part('label').value.trim(),
            type: part('type').value,
            required: part('required').checked,
            multiple: part('multiple').checked,
            allowed: part('allowed').value.split('\n').map((v) => v.trim()).filter(Boolean),
            hint: part('hint').value.trim()
        });
    }

    function buildCard(name) {
        const value = settings.get(name) || guess(name);
        settings.set(name, value);
        const card = document.getElementById('parameterTemplate').content.firstElementChild.cloneNode(true);
        card.dataset.name = name;
        card.querySelector('legend').textContent = ':' + name;
        const part = (key) => card.querySelector(`[data-part="${key}"]`);
        part('label').value = value.label === name ? '' : value.label;
        part('type').value = value.type;
        part('required').checked = value.required;
        part('multiple').checked = value.multiple;
        part('allowed').value = value.allowed.join('\n');
        part('hint').value = value.hint;
        // A list of accepted values makes no sense for dates.
        const toggleAllowed = () => {
            part('allowed').disabled = /DATE|SHAMSI/.test(part('type').value);
            if (part('allowed').disabled) part('allowed').value = '';
            part('multiple').disabled = !['TEXT', 'NUMBER'].includes(part('type').value);
            if (part('multiple').disabled) part('multiple').checked = false;
        };
        part('type').addEventListener('change', toggleAllowed);
        toggleAllowed();
        return card;
    }

    function buildTrialField(name) {
        const label = document.createElement('label');
        label.className = 'pcb-field';
        label.dataset.name = name;
        const title = document.createElement('span');
        title.className = 'pcb-label mono';
        title.dir = 'ltr';
        title.textContent = ':' + name;
        const input = document.createElement('input');
        input.className = 'pcb-input';
        input.name = 'trial.' + name;
        input.dir = 'auto';
        input.autocomplete = 'off';
        input.placeholder = /date|time/.test(name) ? '1405/07/01' : '';
        // Enter would otherwise submit the form and save the report.
        input.addEventListener('keydown', (event) => {
            if (event.key !== 'Enter') return;
            event.preventDefault();
            document.getElementById('trialButton').click();
        });
        label.append(title, input);
        return label;
    }

    /** Adds and removes only what changed, so typing in the query never clears another field. */
    function reconcile(container, names, build) {
        [...container.children].forEach((el) => { if (!names.includes(el.dataset.name)) el.remove(); });
        names.forEach((name, index) => {
            const existing = [...container.children].find((el) => el.dataset.name === name);
            const el = existing || build(name);
            if (container.children[index] !== el) container.insertBefore(el, container.children[index] || null);
        });
    }

    function syncParameters() {
        [...cards.children].forEach(readCard);
        const all = placeholders();
        const names = all.filter((name) => !serverParameters.includes(name));
        reconcile(cards, names, buildCard);
        reconcile(trialFields, names, buildTrialField);
        document.getElementById('parametersWrap').hidden = names.length === 0;
        document.getElementById('trialDepartmentWrap').hidden = !all.includes('allowed_departments');
        document.getElementById('rowFilterNote').hidden = !sql.value.trim()
            || all.some((name) => serverParameters.includes(name));
    }

    function collectParameters() {
        syncParameters();
        document.getElementById('reportParameters').value =
            JSON.stringify([...cards.children].map((card) => settings.get(card.dataset.name)));
    }

    function showTrial(reply) {
        const target = document.getElementById('trialResult');
        const {escapeHtml} = window.PcbUI;
        if (reply.errorMessage) {
            target.innerHTML = `<div class="report-warning" dir="auto">${escapeHtml(reply.errorMessage)}</div>`;
            return;
        }
        const head = reply.columns.map((c) => `<th dir="auto">${escapeHtml(c)}</th>`).join('');
        const body = reply.rows.map((row) =>
            `<tr>${row.map((cell) => `<td dir="auto">${escapeHtml(cell)}</td>`).join('')}</tr>`).join('');
        const figures = reply.summary
            ? ` تعداد کل: ${reply.summary.count}` + Object.entries(reply.summary.sums).map(([c, v]) => ` · جمع ${c}: ${v}`).join('')
            : '';
        const note = reply.rows.length === 0 ? 'کوئری درست اجرا شد ولی ردیفی برنگرداند.'
            : reply.truncated ? `${reply.rows.length} ردیف نخست نشان داده شده است.` : `${reply.rows.length} ردیف.`;
        target.innerHTML = `<p class="pcb-hint">${note}${escapeHtml(figures)}</p>`
            + `<div class="md-table-wrap"><table class="md-table"><thead><tr>${head}</tr></thead><tbody>${body}</tbody></table></div>`;
    }

    async function runTrial(button) {
        collectParameters();
        button.disabled = true;
        document.getElementById('trialResult').textContent = 'در حال اجرا...';
        try {
            const res = await fetch(form.dataset.trialUrl, {method: 'POST', body: new FormData(form)});
            if (!(res.headers.get('content-type') || '').includes('json')) throw new Error();
            showTrial(await res.json());
        } catch {
            showTrial({errorMessage: 'درخواست انجام نشد. ورود خود را بررسی کنید.'});
        } finally {
            button.disabled = false;
        }
    }

    try {
        JSON.parse(document.getElementById('reportParameters').value || '[]')
            .forEach((p) => settings.set(p.name, {...guess(p.name), multiple: false, ...p}));
    } catch {
        // A damaged value starts with empty settings. The server refuses it as well.
    }
    window.PcbUI.actions({ syncParameters, collectParameters, runTrial });
    syncParameters();
})();
