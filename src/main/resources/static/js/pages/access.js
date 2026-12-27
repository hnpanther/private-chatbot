/** Requests and members of chatbots: one dialog for a decision, a new member and a changed limit. */
const accessForm = document.getElementById('accessForm');
const limitChoices = document.getElementById('limitChoices');
const pickedDocuments = document.getElementById('pickedDocuments');
const documentSearch = document.getElementById('documentSearch');
const memberAccount = document.getElementById('memberAccount');
const memberBot = document.getElementById('memberBot');
const chosenPerson = document.getElementById('chosenPerson');

/** Chatbot of the open dialog. Its documents can be chosen. */
let botId = '';

/** The categories and documents are sent only for limited access. */
function toggleLimit() {
    const limited = accessForm.elements.allDocuments.value === 'false';
    limitChoices.hidden = !limited;
    limitChoices.querySelectorAll('input').forEach(field => { field.disabled = !limited; });
}

/** Hidden required fields would block the form without a message, so they are disabled as well. */
function show(id, visible) {
    const part = document.getElementById(id);
    part.hidden = !visible;
    part.querySelectorAll('input, select, textarea').forEach(field => { field.disabled = !visible; });
}

// ── Search with suggestions ─────────────────────────────────────────────────

/**
 * Shows the matching rows of the server below a search field.
 *
 * @param {HTMLInputElement} input search field
 * @param {string} listId element for the suggestions
 * @param {string} url address that answers with a JSON list
 * @param {function(object): string[]} label title and optional second line of one row
 * @param {function(object): void} pick called with the chosen row
 */
function suggestions(input, listId, url, label, pick) {
    const list = document.getElementById(listId);
    let timer = null;
    let latest = 0;

    function close() {
        clearTimeout(timer);
        latest++; // An answer that is still on the way must not open the list again.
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
        } catch (error) { /* Shown below. */ }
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
                const part = document.createElement(tag);
                part.dir = 'auto';
                part.textContent = text;
                button.append(part);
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
            event.preventDefault(); // Enter never sends the dialog from a search field.
            if (items.length === 1) items[0].click();
        }
    });
    list.addEventListener('keydown', event => {
        const step = {ArrowDown: 'nextElementSibling', ArrowUp: 'previousElementSibling'}[event.key];
        if (!step) return;
        event.preventDefault();
        (document.activeElement[step] || input).focus();
    });
    // Leaving the field and its list closes the list.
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

const closeDocuments = suggestions(documentSearch, 'documentList', accessForm.dataset.documents, row => [row.name], row => {
    addDocument(String(row.id), row.name);
    documentSearch.value = '';
});

/** One chosen document with its hidden form field. */
function addDocument(id, name) {
    if (pickedDocuments.querySelector(`input[value="${CSS.escape(id)}"]`)) return;
    const chip = document.createElement('span');
    chip.className = 'pcb-badge pcb-badge-info';
    const text = document.createElement('span');
    text.dir = 'auto';
    text.textContent = name;
    const field = document.createElement('input');
    field.type = 'hidden';
    field.name = 'documentIds';
    field.value = id;
    const remove = document.createElement('button');
    remove.type = 'button';
    remove.dataset.click = 'removeDocument';
    remove.setAttribute('aria-label', 'حذف ' + name + ' از فهرست');
    remove.textContent = '×';
    chip.append(text, field, remove);
    pickedDocuments.append(chip);
}

// ── Dialog ──────────────────────────────────────────────────────────────────

function open({title, action, accept, bot, reject = '', member = false, all = true, categories = [], documents = []}) {
    accessForm.reset();
    accessForm.action = action;
    document.getElementById('accessTitle').textContent = title;
    document.getElementById('acceptButton').textContent = accept;
    const rejectButton = document.getElementById('rejectButton');
    rejectButton.hidden = !reject;
    if (reject) rejectButton.setAttribute('formaction', reject);
    show('newMemberFields', member);
    show('reviewNoteField', Boolean(reject));
    botId = bot;
    chosenPerson.textContent = '';
    pickedDocuments.replaceChildren();
    documents.forEach(([id, name]) => addDocument(id, name));
    accessForm.elements.allDocuments.value = String(all);
    accessForm.querySelectorAll('[name="categoryIds"]').forEach(box => { box.checked = categories.includes(box.value); });
    toggleLimit();
    closePeople();
    closeDocuments();
    window.PcbUI.openDialog('accessDialog');
}

/** Tells about a missing choice before the dialog and its content are lost. */
accessForm.addEventListener('submit', event => {
    const accepts = !event.submitter || event.submitter.id === 'acceptButton';
    if (accepts && accessForm.elements.allDocuments.value === 'false'
            && !limitChoices.querySelector('[name="categoryIds"]:checked, [name="documentIds"]')) {
        event.preventDefault();
        window.PcbUI.toast('حداقل یک دسته یا یک سند را انتخاب کنید.', 'error');
    }
});

/** Documents and people belong to the chosen chatbot. */
function changeBot() {
    botId = memberBot.value;
    pickedDocuments.replaceChildren();
    chosenPerson.textContent = '';
}

function addMember() {
    open({title: 'افزودن کاربر به چت‌بات', action: accessForm.dataset.add, accept: 'ثبت دسترسی', member: true, bot: ''});
    // The list may be filtered by a chatbot, which is then the likely choice.
    const filtered = document.querySelector('#listFilter [name="botId"]').value;
    if (filtered) memberBot.value = filtered;
    changeBot();
}

function review(button) {
    open({title: button.dataset.name, action: button.dataset.approve, accept: 'تأیید و فعال‌کردن',
        reject: button.dataset.reject, bot: button.dataset.bot});
}

function editLimit(button) {
    const documents = Array.from(button.closest('tr').querySelectorAll('[data-document]'), row => [row.dataset.document, row.textContent]);
    open({title: button.dataset.name, action: button.dataset.url, accept: 'ذخیره', bot: button.dataset.bot,
        all: button.dataset.all === 'true', categories: (button.dataset.categories || '').split(','), documents});
}

function removeDocument(button) {
    button.parentElement.remove();
}

window.PcbUI.actions({toggleLimit, changeBot, addMember, review, editLimit, removeDocument});
