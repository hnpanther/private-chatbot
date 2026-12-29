/**
 * Unified access control dialog for chatbot requests, users, role groups, and organizational departments.
 * Loads ONLY the categories and documents belonging to the currently selected chatbot via /admin/access/scope-options.
 */
const accessForm = document.getElementById('accessForm');
const limitChoices = document.getElementById('limitChoices');
const scopedCategoriesEl = document.getElementById('scopedCategories');
const scopedDocumentsEl = document.getElementById('scopedDocumentsList');
const pickedDocuments = document.getElementById('pickedDocuments');
const documentSearch = document.getElementById('documentSearch');
const limitSummary = document.getElementById('limitSummary');
const memberAccount = document.getElementById('memberAccount');
const memberBot = document.getElementById('memberBot');
const chosenPerson = document.getElementById('chosenPerson');

/** Currently active chatbot ID inside the dialog. */
let botId = '';
/** Latest loaded scope options ({categories: [...], documents: [...]}) for botId. */
let currentScope = {categories: [], documents: []};
/** Selected category IDs (as strings) -> display names for categories preserved during edit. */
let selectedCategoryIds = new Set();
let preservedCategoryNames = new Map();
/** Selected document IDs (as strings) -> document names. */
let selectedDocs = new Map();
/** Monotonic sequence counter to discard stale async responses when switching chatbots quickly. */
let scopeFetchSeq = 0;
let serverSearchTimer = null;

/** Enables or hides the limited document/category picker section. */
function toggleLimit() {
    const limited = accessForm.elements.allDocuments.value === 'false';
    limitChoices.hidden = !limited;
    limitChoices.querySelectorAll('input').forEach(field => { field.disabled = !limited; });
    if (limited && botId) {
        loadScopeOptions(botId);
    }
}

/** Disables hidden fields so HTML5 validation never blocks submission silently. */
function show(id, visible) {
    const part = document.getElementById(id);
    if (!part) return;
    part.hidden = !visible;
    part.querySelectorAll('input, select, textarea').forEach(field => { field.disabled = !visible; });
}

// ── People autocomplete search ──────────────────────────────────────────────

/**
 * Displays matching accounts below the user input field.
 */
function suggestions(input, listId, url, label, pick) {
    const list = document.getElementById(listId);
    let timer = null;
    let latest = 0;

    function close() {
        clearTimeout(timer);
        latest++;
        list.hidden = true;
        list.replaceChildren();
    }

    function note(text) {
        const line = document.createElement('div');
        line.className = 'picker-note';
        line.textContent = text;
        list.replaceChildren(line);
    }

    async function search() {
        const mine = ++latest;
        let rows = null;
        try {
            const answer = await fetch(url + '?' + new URLSearchParams({chatbotId: botId, q: input.value.trim()}));
            if (answer.ok && !answer.redirected) rows = await answer.json();
        } catch (error) { /* Error message shown below. */ }
        if (mine !== latest) return;
        list.hidden = false;
        if (rows === null) return note('جستجو انجام نشد. صفحه را تازه کنید.');
        if (!rows.length) return note('موردی پیدا نشد.');
        list.replaceChildren(...rows.map(row => {
            const [title, detail] = label(row);
            const button = document.createElement('button');
            button.type = 'button';
            button.className = 'picker-item';
            for (const [tag, text] of [['strong', title], ['span', detail]]) {
                if (!text) continue;
                const el = document.createElement(tag);
                el.dir = 'auto';
                el.textContent = text;
                button.append(el);
            }
            button.addEventListener('click', () => { close(); pick(row); });
            return button;
        }));
    }

    input.addEventListener('focus', () => { if (list.hidden) search(); });
    input.addEventListener('input', () => { clearTimeout(timer); timer = setTimeout(search, 200); });
    input.addEventListener('keydown', event => {
        const items = list.querySelectorAll('.picker-item');
        if (event.key === 'ArrowDown' && items.length) {
            event.preventDefault();
            items[0].focus();
        } else if (event.key === 'Enter') {
            event.preventDefault();
            if (items.length === 1) items[0].click();
        }
    });
    list.addEventListener('keydown', event => {
        const step = {ArrowDown: 'nextElementSibling', ArrowUp: 'previousElementSibling'}[event.key];
        if (!step) return;
        event.preventDefault();
        (document.activeElement[step] || input).focus();
    });
    input.parentElement.addEventListener('focusout', event => {
        if (event.relatedTarget && !list.contains(event.relatedTarget) && event.relatedTarget !== input) close();
    });
    return close;
}

const closePeople = suggestions(memberAccount, 'peopleList', accessForm.dataset.people,
    person => [person.fullName || person.username, person.username + (person.member ? ' · عضو فعلی' : '')],
    person => {
        memberAccount.value = person.username;
        chosenPerson.textContent = (person.fullName || person.username)
            + (person.member ? ' عضو این چت‌بات است و محدودهٔ اسناد او با این انتخاب جایگزین می‌شود.' : ' انتخاب شد.');
    });
memberAccount.addEventListener('input', () => { chosenPerson.textContent = ''; });

// ── Chatbot-scoped categories & document checklist ──────────────────────────

/** Fetches ONLY the categories and documents belonging to the selected chatbot. */
async function loadScopeOptions(targetBotId) {
    if (!targetBotId) {
        currentScope = {categories: [], documents: []};
        renderCategories();
        renderDocumentsList();
        updateSummary();
        return;
    }
    const seq = ++scopeFetchSeq;
    limitSummary.textContent = 'در حال بارگذاری اسناد این چت‌بات...';
    scopedCategoriesEl.replaceChildren();
    scopedDocumentsEl.replaceChildren();
    try {
        const resp = await fetch(accessForm.dataset.scopeOptions + '?' + new URLSearchParams({chatbotId: targetBotId}));
        if (seq !== scopeFetchSeq) return;
        if (!resp.ok || resp.redirected) {
            limitSummary.textContent = 'خطا در دریافت اسناد این چت‌بات. صفحه را تازه کنید.';
            return;
        }
        const data = await resp.json();
        if (seq !== scopeFetchSeq) return;
        currentScope = {
            categories: Array.isArray(data.categories) ? data.categories : [],
            documents: Array.isArray(data.documents) ? data.documents : []
        };
        renderCategories();
        renderDocumentsList();
        renderPickedChips();
        updateSummary();
    } catch (error) {
        if (seq === scopeFetchSeq) {
            limitSummary.textContent = 'خطا در ارتباط با سرور برای دریافت فهرست اسناد.';
        }
    }
}

/** Renders clickable category checkbox pills strictly scoped to the selected chatbot. */
function renderCategories() {
    scopedCategoriesEl.replaceChildren();
    const limited = accessForm.elements.allDocuments.value === 'false';
    const seen = new Set();
    const items = [];

    for (const cat of currentScope.categories) {
        const idStr = String(cat.id);
        seen.add(idStr);
        items.push({id: idStr, name: cat.name, docCount: cat.docCount});
    }
    // Keep any previously saved category visible during edit even if its doc count in this bot is currently 0.
    for (const savedId of selectedCategoryIds) {
        if (!seen.has(savedId)) {
            items.push({id: savedId, name: preservedCategoryNames.get(savedId) || ('دسته #' + savedId), docCount: 0});
        }
    }

    if (!items.length) {
        const empty = document.createElement('span');
        empty.className = 'pcb-hint';
        empty.textContent = 'این چت‌بات هنوز سند دسته‌بندی‌شده‌ای ندارد.';
        scopedCategoriesEl.append(empty);
        return;
    }

    for (const item of items) {
        const label = document.createElement('label');
        label.className = 'scope-cat-pill' + (selectedCategoryIds.has(item.id) ? ' checked' : '');
        const box = document.createElement('input');
        box.type = 'checkbox';
        box.name = 'categoryIds';
        box.value = item.id;
        box.checked = selectedCategoryIds.has(item.id);
        box.disabled = !limited;
        box.addEventListener('change', () => {
            if (box.checked) {
                selectedCategoryIds.add(item.id);
            } else {
                selectedCategoryIds.delete(item.id);
            }
            label.classList.toggle('checked', box.checked);
            updateSummary();
        });
        const title = document.createElement('span');
        title.textContent = item.name;
        const count = document.createElement('span');
        count.className = 'scope-cat-count';
        count.textContent = item.docCount + ' سند';
        label.append(box, title, count);
        scopedCategoriesEl.append(label);
    }
}

/** Builds a categoryId -> categoryName map for quick badge display on each document row. */
function categoryNameMap() {
    const map = new Map();
    for (const c of currentScope.categories) {
        map.set(Number(c.id), c.name);
    }
    return map;
}

/** Renders the scrollable checklist of documents strictly belonging to the chosen chatbot. */
function renderDocumentsList(overrideDocs = null) {
    scopedDocumentsEl.replaceChildren();
    const limited = accessForm.elements.allDocuments.value === 'false';
    const q = documentSearch.value.trim().toLowerCase();
    const source = overrideDocs || currentScope.documents;
    const filtered = overrideDocs
        ? source
        : (q ? source.filter(d => (d.name || '').toLowerCase().includes(q)) : source);

    if (!source.length) {
        const note = document.createElement('div');
        note.className = 'picker-note';
        note.textContent = 'این چت‌بات هنوز سندی ندارد.';
        scopedDocumentsEl.append(note);
        return;
    }
    if (!filtered.length) {
        const note = document.createElement('div');
        note.className = 'picker-note';
        note.textContent = 'سندی با این عبارت در این چت‌بات پیدا نشد.';
        scopedDocumentsEl.append(note);
        return;
    }

    const catNames = categoryNameMap();
    for (const doc of filtered) {
        const idStr = String(doc.id);
        const checked = selectedDocs.has(idStr);
        const row = document.createElement('label');
        row.className = 'scoped-doc-item' + (checked ? ' checked' : '');
        row.dataset.docId = idStr;

        const box = document.createElement('input');
        box.type = 'checkbox';
        box.checked = checked;
        box.disabled = !limited;
        box.addEventListener('change', () => {
            if (box.checked) {
                selectedDocs.set(idStr, doc.name);
            } else {
                selectedDocs.delete(idStr);
            }
            row.classList.toggle('checked', box.checked);
            renderPickedChips();
            updateSummary();
        });

        const nameSpan = document.createElement('span');
        nameSpan.className = 'scoped-doc-name';
        nameSpan.dir = 'auto';
        nameSpan.textContent = doc.name;

        const badges = document.createElement('span');
        badges.className = 'scoped-doc-tags';
        if (doc.globalScope) {
            const gBadge = document.createElement('span');
            gBadge.className = 'pcb-badge pcb-badge-neutral';
            gBadge.textContent = 'عمومی';
            badges.append(gBadge);
        }
        if (Array.isArray(doc.categoryIds)) {
            for (const cid of doc.categoryIds) {
                const cname = catNames.get(Number(cid));
                if (cname) {
                    const cBadge = document.createElement('span');
                    cBadge.className = 'pcb-badge pcb-badge-info';
                    cBadge.textContent = cname;
                    badges.append(cBadge);
                }
            }
        }
        row.append(box, nameSpan, badges);
        scopedDocumentsEl.append(row);
    }
}

/** Syncs the hidden form inputs and removable chips for all selected individual documents. */
function renderPickedChips() {
    pickedDocuments.replaceChildren();
    const limited = accessForm.elements.allDocuments.value === 'false';
    for (const [id, name] of selectedDocs.entries()) {
        const chip = document.createElement('span');
        chip.className = 'pcb-badge pcb-badge-info';
        const text = document.createElement('span');
        text.dir = 'auto';
        text.textContent = name;
        const field = document.createElement('input');
        field.type = 'hidden';
        field.name = 'documentIds';
        field.value = id;
        field.disabled = !limited;
        const remove = document.createElement('button');
        remove.type = 'button';
        remove.dataset.click = 'removeDocument';
        remove.dataset.docId = id;
        remove.setAttribute('aria-label', 'حذف ' + name + ' از فهرست');
        remove.textContent = '×';
        chip.append(text, field, remove);
        pickedDocuments.append(chip);
    }
}

/** Updates the live selection counter above the scoped category and document pickers. */
function updateSummary() {
    const catCount = selectedCategoryIds.size;
    const docCount = selectedDocs.size;
    if (catCount === 0 && docCount === 0) {
        limitSummary.textContent = 'هنوز دسته یا سندی انتخاب نشده است (حداقل یک مورد انتخاب کنید).';
        return;
    }
    const parts = [];
    if (catCount > 0) parts.push(catCount + ' دستهٔ سند');
    if (docCount > 0) parts.push(docCount + ' سند مشخص');
    limitSummary.textContent = 'انتخاب فعلی: ' + parts.join(' و ') + ' از این چت‌بات';
}

documentSearch.addEventListener('input', () => {
    renderDocumentsList();
    // Fallback server query only when the chatbot has >= 200 documents (client buffer cap).
    if (currentScope.documents.length >= 200 && botId) {
        clearTimeout(serverSearchTimer);
        serverSearchTimer = setTimeout(async () => {
            const q = documentSearch.value.trim();
            if (!q) {
                renderDocumentsList();
                return;
            }
            try {
                const resp = await fetch(accessForm.dataset.documents + '?' + new URLSearchParams({chatbotId: botId, q}));
                if (resp.ok && !resp.redirected) {
                    const rows = await resp.json();
                    renderDocumentsList(rows);
                }
            } catch (error) { /* Client-filtered list remains visible. */ }
        }, 220);
    }
});

documentSearch.addEventListener('keydown', event => {
    if (event.key === 'Enter') event.preventDefault();
});

// ── Dialog orchestration ────────────────────────────────────────────────────

function toggleMemberAccessMode() {
    const sel = document.getElementById('memberAccessEnabled');
    const blocking = sel && !sel.disabled && sel.value === 'false';
    const fs = document.getElementById('limitFieldset');
    if (fs) {
        fs.hidden = blocking;
        // Enabled again as well, otherwise the choice of documents is missing from every later submit.
        fs.querySelectorAll('input').forEach(i => { i.disabled = blocking; });
    }
    if (!blocking) toggleLimit();
}

/** Shows or hides the optional custom SMS message textarea when the approval SMS checkbox toggles. */
function toggleSmsMessageField() {
    const box = document.getElementById('notifyBySms');
    const wrap = document.getElementById('smsMessageWrap');
    const area = document.getElementById('reviewSmsMessage');
    const active = Boolean(box && !box.disabled && box.checked);
    if (wrap) wrap.hidden = !active;
    if (area) area.disabled = !active;
}

function openDialog({
    title,
    action,
    accept,
    bot,
    reject = '',
    member = false,
    roleMode = false,
    deptMode = false,
    roleId = '',
    deptId = '',
    all = true,
    categories = [],
    categoryNames = new Map(),
    documents = []
}) {
    accessForm.reset();
    accessForm.action = action;
    document.getElementById('accessTitle').textContent = title;
    document.getElementById('acceptButton').textContent = accept;
    const rejectButton = document.getElementById('rejectButton');
    rejectButton.hidden = !reject;
    if (reject) rejectButton.setAttribute('formaction', reject);

    show('botPickerField', member || roleMode || deptMode);
    show('newMemberFields', member);
    show('rolePickerFields', roleMode);
    show('deptPickerFields', deptMode);
    show('notifySmsField', Boolean(reject));
    show('reviewNoteField', Boolean(reject));

    if (reject) {
        const smsBox = document.getElementById('notifyBySms');
        if (smsBox) smsBox.checked = accessForm.dataset.otpEnabled === 'true';
        toggleSmsMessageField();
    }

    if (roleMode && roleId) {
        const roleSel = document.getElementById('memberRole');
        if (roleSel) roleSel.value = String(roleId);
    }
    if (deptMode && deptId) {
        const deptSel = document.getElementById('memberDept');
        if (deptSel) deptSel.value = String(deptId);
    }
    if ((member || roleMode || deptMode) && bot) {
        memberBot.value = String(bot);
    }

    botId = bot || memberBot.value;
    chosenPerson.textContent = '';
    documentSearch.value = '';
    selectedCategoryIds = new Set(categories.filter(Boolean).map(String));
    preservedCategoryNames = categoryNames;
    selectedDocs = new Map(documents.map(([id, name]) => [String(id), name]));

    accessForm.elements.allDocuments.value = String(all);
    renderPickedChips();
    toggleMemberAccessMode();
    closePeople();
    window.PcbUI.openDialog('accessDialog');
}

/** Prevents submitting a restricted scope without selecting at least one category or document. */
accessForm.addEventListener('submit', event => {
    const accepts = !event.submitter || event.submitter.id === 'acceptButton';
    const sel = document.getElementById('memberAccessEnabled');
    const blocking = sel && !sel.disabled && sel.value === 'false';
    if (accepts && !blocking && accessForm.elements.allDocuments.value === 'false'
            && selectedCategoryIds.size === 0 && selectedDocs.size === 0) {
        event.preventDefault();
        window.PcbUI.toast('حداقل یک دسته یا یک سند از این چت‌بات انتخاب کنید.', 'error');
    }
});

/** Reloads chatbot-scoped categories and documents whenever the user switches the target chatbot. */
function changeBot() {
    botId = memberBot.value;
    selectedCategoryIds.clear();
    preservedCategoryNames.clear();
    selectedDocs.clear();
    documentSearch.value = '';
    chosenPerson.textContent = '';
    renderPickedChips();
    if (accessForm.elements.allDocuments.value === 'false') {
        loadScopeOptions(botId);
    } else {
        currentScope = {categories: [], documents: []};
    }
}

/** Reads saved category names and document items from a table row's rendered badges. */
function readRowSelections(button) {
    const row = button.closest('tr');
    const documents = Array.from(row.querySelectorAll('[data-document]'), el => [el.dataset.document, el.textContent]);
    const categoryNames = new Map();
    row.querySelectorAll('[data-category]').forEach(el => {
        categoryNames.set(el.dataset.category, el.textContent);
    });
    const categories = (button.dataset.categories || '').split(',').filter(Boolean);
    return {documents, categories, categoryNames};
}

function defaultFilteredBot() {
    const filter = document.querySelector('#listFilter [name="botId"]');
    return filter && filter.value ? filter.value : memberBot.value;
}

function addMember() {
    const initialBot = defaultFilteredBot();
    openDialog({
        title: 'اعطای دسترسی به کاربر برای چت‌بات',
        action: accessForm.dataset.add,
        accept: 'ثبت دسترسی کاربر',
        member: true,
        bot: initialBot,
        all: true
    });
}

function addRoleLimit() {
    const initialBot = defaultFilteredBot();
    openDialog({
        title: 'اعطای دسترسی گروه به چت‌بات',
        action: accessForm.dataset.roleSave,
        accept: 'ذخیره دسترسی گروه',
        roleMode: true,
        bot: initialBot,
        all: true
    });
}

function addDepartmentAccess() {
    const initialBot = defaultFilteredBot();
    openDialog({
        title: 'اعطای دسترسی واحد سازمانی به چت‌بات',
        action: accessForm.dataset.deptSave,
        accept: 'ذخیره دسترسی واحد',
        deptMode: true,
        bot: initialBot,
        all: true
    });
}

function editRoleLimit(button) {
    const {documents, categories, categoryNames} = readRowSelections(button);
    openDialog({
        title: button.dataset.name,
        action: button.dataset.url,
        accept: 'ذخیره تغییرات',
        roleMode: true,
        bot: button.dataset.bot,
        roleId: button.dataset.role,
        all: button.dataset.all === 'true',
        categories,
        categoryNames,
        documents
    });
}

function editDepartmentAccess(button) {
    const {documents, categories, categoryNames} = readRowSelections(button);
    openDialog({
        title: button.dataset.name,
        action: button.dataset.url,
        accept: 'ذخیره تغییرات',
        deptMode: true,
        bot: button.dataset.bot,
        deptId: button.dataset.dept,
        all: button.dataset.all === 'true',
        categories,
        categoryNames,
        documents
    });
}

function review(button) {
    openDialog({
        title: button.dataset.name,
        action: button.dataset.approve,
        accept: 'تأیید و فعال‌کردن',
        reject: button.dataset.reject,
        bot: button.dataset.bot,
        all: true
    });
}

function editLimit(button) {
    const {documents, categories, categoryNames} = readRowSelections(button);
    openDialog({
        title: button.dataset.name,
        action: button.dataset.url,
        accept: 'ذخیره تغییرات',
        bot: button.dataset.bot,
        all: button.dataset.all === 'true',
        categories,
        categoryNames,
        documents
    });
}

function removeDocument(button) {
    const id = button.dataset.docId;
    if (id) {
        selectedDocs.delete(id);
        const checkbox = scopedDocumentsEl.querySelector(`[data-doc-id="${CSS.escape(id)}"] input[type="checkbox"]`);
        if (checkbox) {
            checkbox.checked = false;
            checkbox.closest('.scoped-doc-item')?.classList.remove('checked');
        }
    }
    renderPickedChips();
    updateSummary();
}

function selectVisibleDocs() {
    scopedDocumentsEl.querySelectorAll('.scoped-doc-item').forEach(row => {
        const id = row.dataset.docId;
        const name = row.querySelector('.scoped-doc-name')?.textContent || '';
        const box = row.querySelector('input[type="checkbox"]');
        if (id && box && !box.disabled) {
            box.checked = true;
            row.classList.add('checked');
            selectedDocs.set(id, name);
        }
    });
    renderPickedChips();
    updateSummary();
}

function clearScopeSelection() {
    selectedCategoryIds.clear();
    selectedDocs.clear();
    renderCategories();
    renderDocumentsList();
    renderPickedChips();
    updateSummary();
}

window.PcbUI.actions({
    toggleLimit,
    toggleMemberAccessMode,
    toggleSmsMessageField,
    changeBot,
    addMember,
    addRoleLimit,
    addDepartmentAccess,
    editRoleLimit,
    editDepartmentAccess,
    review,
    editLimit,
    removeDocument,
    selectVisibleDocs,
    clearScopeSelection
});
