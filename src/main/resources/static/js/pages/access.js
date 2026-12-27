/** Requests and members of chatbots: one dialog for a decision, a new member and a changed limit. */
const accessForm = document.getElementById('accessForm');

/** The categories are sent only for limited access. */
function toggleLimit() {
    const limited = accessForm.elements.allDocuments.value === 'false';
    const choices = accessForm.querySelector('.document-type-choices');
    choices.hidden = !limited;
    choices.querySelectorAll('input').forEach(box => { box.disabled = !limited; });
}

/** Hidden required fields would block the form without a message, so they are disabled as well. */
function show(id, visible) {
    const part = document.getElementById(id);
    part.hidden = !visible;
    part.querySelectorAll('input, select, textarea').forEach(field => { field.disabled = !visible; });
}

function open({title, action, accept, reject = '', member = false, all = true, categories = []}) {
    accessForm.reset();
    accessForm.action = action;
    document.getElementById('accessTitle').textContent = title;
    document.getElementById('acceptButton').textContent = accept;
    const rejectButton = document.getElementById('rejectButton');
    rejectButton.hidden = !reject;
    if (reject) rejectButton.setAttribute('formaction', reject);
    show('newMemberFields', member);
    show('reviewNoteField', Boolean(reject));
    accessForm.elements.allDocuments.value = String(all);
    accessForm.querySelectorAll('[name="categoryIds"]').forEach(box => { box.checked = categories.includes(box.value); });
    toggleLimit();
    window.PcbUI.openDialog('accessDialog');
}

window.PcbUI.actions({
    toggleLimit,
    addMember: () => open({title: 'افزودن کاربر به چت‌بات', action: accessForm.dataset.add, accept: 'ثبت دسترسی', member: true}),
    review: (button) => open({title: button.dataset.name, action: button.dataset.approve, accept: 'تأیید و فعال‌کردن',
        reject: button.dataset.reject}),
    editLimit: (button) => open({title: button.dataset.name, action: button.dataset.url, accept: 'ذخیره',
        all: button.dataset.all === 'true', categories: (button.dataset.categories || '').split(',')})
});
