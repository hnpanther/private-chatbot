/** Knowledge base page: uploads, assignments and live job status. */
const contextPath = document.body.dataset.contextPath;

/** Fill plain form controls without injecting document text into markup. */
function editCatalog(button) {
    const form = document.getElementById('catalogForm');
    form.action = button.dataset.url;
    for (const field of form.elements) {
        // A document can have several types, so each type is a checkbox.
        if (field.type === 'checkbox') field.checked = (button.dataset.type || '').split(',').includes(field.value);
        else if (field.name && Object.hasOwn(button.dataset, field.name)) field.value = button.dataset[field.name];
    }
    document.getElementById('catalogConfidence').textContent =
        'امتیاز شناسنامه ' + button.dataset.confidence + ' از ۱۰۰ · بازسازی خودکار اطلاعات تأییدشده را تغییر نمی‌دهد.';
    window.PcbUI.openDialog('catalogModal');
}

/** Files waiting in the upload dialog. A second selection adds to the first one. */
let uploadFiles = [];
let uploading = false;

function openUploadDialog() {
    if (!uploading) {
        uploadFiles = [];
        renderUploadFiles();
        const globalToggle = document.getElementById('uploadGlobalScope');
        if (globalToggle) {
            globalToggle.checked = false;
            toggleBotChecklist('uploadGlobalScope', 'uploadBotsWrap');
        }
        document.querySelectorAll('.upload-bot-check, .upload-category-check').forEach(cb => cb.checked = false);
    }
    window.PcbUI.openDialog('uploadDocModal');
}

function addUploadFiles(files) {
    if (uploading) return;
    const limit = Number(document.getElementById('uploadDocForm').dataset.maxBytes);
    for (const file of files) {
        const known = uploadFiles.some(item => item.file.name === file.name
            && item.file.size === file.size && item.file.lastModified === file.lastModified);
        if (known) continue;
        const tooLarge = limit > 0 && file.size > limit;
        uploadFiles.push({file, blocked: tooLarge || file.size === 0,
            note: tooLarge ? 'بزرگ‌تر از حد مجاز' : file.size === 0 ? 'فایل خالی' : ''});
    }
    renderUploadFiles();
}

/** File names are untrusted, so the list is built from text nodes only. */
function renderUploadFiles(message) {
    const list = document.getElementById('selectedFilesPreview');
    list.replaceChildren(...uploadFiles.map(item => {
        const row = document.createElement('li');
        row.style.cssText = 'display:flex;align-items:center;gap:.5rem;padding:.25rem 0;';
        const name = document.createElement('span');
        name.dir = 'auto';
        name.style.cssText = 'flex:1;min-width:0;overflow-wrap:anywhere;';
        name.textContent = item.file.name;
        const note = document.createElement('span');
        const large = item.file.size >= 1048576;
        note.textContent = item.note || (large ? item.file.size / 1048576 : Math.max(1, Math.round(item.file.size / 1024)))
            .toLocaleString('fa-IR', {maximumFractionDigits: 1}) + (large ? ' مگابایت' : ' کیلوبایت');
        note.style.color = item.blocked || item.failed ? 'var(--danger)' : 'var(--text-muted)';
        const remove = document.createElement('button');
        remove.type = 'button';
        remove.className = 'pcb-btn pcb-btn-icon sm pcb-btn-ghost';
        remove.setAttribute('aria-label', 'حذف ' + item.file.name + ' از فهرست');
        remove.innerHTML = '<i class="bi bi-x-lg"></i>';
        remove.disabled = uploading;
        remove.onclick = () => { uploadFiles = uploadFiles.filter(other => other !== item); renderUploadFiles(); };
        row.append(name, note, remove);
        return row;
    }));
    const count = uploadFiles.length;
    document.getElementById('uploadSummary').textContent =
        message || (count ? count.toLocaleString('fa-IR') + ' فایل انتخاب شد' : '');
    document.getElementById('uploadSubmit').disabled = uploading;
}

/** Sends one stored selection entry and records its outcome on the entry. */
async function sendUploadFile(form, item) {
    const data = new FormData(form);
    data.delete('files');
    data.append('file', item.file);
    try {
        const res = await fetch(form.dataset.fileUrl, {method: 'POST', body: data});
        if (res.status === 413) throw new Error('بزرگ‌تر از حد مجاز');
        if (res.status === 403) throw new Error('اجازهٔ بارگذاری ندارید');
        if (!res.ok || !(res.headers.get('content-type') || '').includes('json')) {
            throw new Error('ارسال نشد. اتصال یا ورود خود را بررسی کنید');
        }
        const reply = await res.json();
        if (reply.status === 'ERROR') throw new Error(reply.message);
        // A duplicate was not stored, so it stays in the list instead of being counted as a success.
        item.done = reply.status === 'ADDED';
        item.blocked = !item.done;
        item.note = item.done ? 'در صف پردازش' : 'تکراری است و ثبت نشد (شاید غیرفعال باشد)';
    } catch (e) {
        item.failed = true;
        item.note = e instanceof TypeError ? 'ارتباط با سرور قطع شد' : e.message;
    }
}

/** New documents are on the first page, which an active search or a later page would hide. */
function showNewDocuments() {
    window.location.assign(window.location.pathname);
}

/** Uploads one file at a time. Finished files leave the list, failed ones stay for another attempt. */
async function startUpload(event) {
    event.preventDefault();
    if (uploading) return;
    const form = event.target;
    const pending = uploadFiles.filter(item => !item.blocked);
    if (!pending.length) return renderUploadFiles('حداقل یک فایل قابل بارگذاری انتخاب کنید');
    const global = document.getElementById('uploadGlobalScope')?.checked;
    if (!global && !form.querySelector('.upload-bot-check:checked')) {
        return renderUploadFiles('حداقل یک چت‌بات را انتخاب کنید');
    }
    uploading = true;
    const warn = e => e.preventDefault();
    window.addEventListener('beforeunload', warn);
    const n = value => value.toLocaleString('fa-IR');
    for (let i = 0; i < pending.length; i++) {
        pending[i].failed = false;
        pending[i].note = 'در حال ارسال';
        renderUploadFiles('ارسال فایل ' + n(i + 1) + ' از ' + n(pending.length));
        await sendUploadFile(form, pending[i]);
    }
    uploading = false;
    window.removeEventListener('beforeunload', warn);
    const added = pending.filter(item => item.done).length;
    uploadFiles = uploadFiles.filter(item => !item.done);
    if (!uploadFiles.length) return showNewDocuments();
    renderUploadFiles(n(added) + ' فایل ثبت شد و ' + n(uploadFiles.length) + ' فایل باقی ماند');
    reloadAfterUpload = reloadAfterUpload || added > 0;
}

/** Set when some files were stored, so closing the dialog refreshes the table behind it. */
let reloadAfterUpload = false;

function toggleBotChecklist(checkboxId, wrapId) {
    const cb = document.getElementById(checkboxId);
    const wrap = document.getElementById(wrapId);
    if (!cb || !wrap) return;
    wrap.style.opacity = cb.checked ? '0.45' : '1';
    wrap.style.pointerEvents = cb.checked ? 'none' : 'auto';
}

function toggleAudienceFields() {
    const cb = document.getElementById('assignRestrictedAudience');
    const wrap = document.getElementById('assignAudienceWrap');
    if (!cb || !wrap) return;
    wrap.hidden = !cb.checked;
}

function openAssignDialog(btn) {
    const docId   = btn.dataset.id;
    const name    = btn.dataset.filename || '';
    const isGlob  = btn.dataset.global === 'true';
    const botIds  = btn.dataset.botids ? btn.dataset.botids.replace(/[\[\] ]/g, '').split(',').filter(Boolean) : [];

    document.getElementById('assignDocForm').action = contextPath + 'admin/documents/' + docId + '/assign';
    document.getElementById('assignDocFilename').textContent = name;

    const globalCb = document.getElementById('assignGlobalScope');
    if (globalCb) {
        globalCb.checked = isGlob;
        toggleBotChecklist('assignGlobalScope', 'assignBotsWrap');
    }

    document.querySelectorAll('.assign-bot-check').forEach(cb => {
        cb.checked = botIds.includes(String(cb.value));
    });

    const restrictedCb = document.getElementById('assignRestrictedAudience');
    if (restrictedCb) {
        restrictedCb.checked = btn.dataset.restricted === 'true';
        const allowedRoles = (btn.dataset.allowedroles || '').split(',').filter(Boolean);
        document.querySelectorAll('.assign-role-check').forEach(cb => {
            cb.checked = allowedRoles.includes(String(cb.value));
        });
        const usersArea = document.getElementById('assignAllowedUsers');
        if (usersArea) {
            usersArea.value = (btn.dataset.allowedusers || '').split(',').filter(Boolean).join('\n');
        }
        toggleAudienceFields();
    }

    // Thymeleaf leaves out an attribute without a value, so a document without a category has none.
    const categories = (btn.dataset.categories || '').split(',');
    document.querySelectorAll('.assign-category-check').forEach(cb => {
        cb.checked = categories.includes(cb.value);
    });

    window.PcbUI.openDialog('assignDocModal');
}

function renderStatusBadge(status) {
    switch (status) {
        case 'INDEXED':
            return '<span class="pcb-badge pcb-badge-success"><span class="status-dot"></span> آماده جستجو</span>';
        case 'QUEUED':
            return '<span class="pcb-badge pcb-badge-neutral" data-active-job><span class="status-dot pulse"></span> در صف انتظار</span>';
        case 'EXTRACTING':
            return '<span class="pcb-badge pcb-badge-info" data-active-job><span class="status-dot pulse"></span> در حال استخراج (Tika)</span>';
        case 'EMBEDDING':
            return '<span class="pcb-badge pcb-badge-brand" data-active-job><span class="status-dot pulse"></span> در حال امبدینگ</span>';
        default:
            return '<span class="pcb-badge pcb-badge-danger"><i class="bi bi-exclamation-triangle"></i> خطا در پردازش</span>';
    }
}

/** Job state is separate from availability of the last published index. */
function paintJob(panel, job) {
    const stages = {WAITING:'در انتظار', VALIDATING:'بررسی فایل', SCANNING:'اسکن امنیتی',
        EXTRACTING:'استخراج متن', OCR:'تشخیص متن تصویر', METADATA:'آماده‌سازی قطعه‌ها',
        EMBEDDING:'بردارسازی', VALIDATING_INDEX:'بررسی نمایه', PUBLISHING:'انتشار'};
    const states = {QUEUED:'در صف', RUNNING:'پردازش', PAUSED:'متوقف', FAILED:'ناموفق'};
    const active = job.state === 'QUEUED' || job.state === 'RUNNING';
    panel.toggleAttribute('data-active-job', active);
    const button = panel.querySelector('button');
    button.value = active ? 'pause' : 'resume';
    button.textContent = active ? 'توقف' : job.state === 'FAILED' ? 'تلاش مجدد' : 'ادامه';
    button.title = active ? 'توقف پس از پایان مرحلهٔ جاری' : 'استفاده از دسته‌های ذخیره‌شده';
    panel.querySelector('progress').value = job.progress;
    const n = value => Number(value).toLocaleString('fa-IR');
    panel.querySelector('[data-label]').textContent = [states[job.state], stages[job.stage],
        n(job.progress) + '٪', 'تلاش ' + n(job.attempts)].filter(Boolean).join(' · ');
    const error = document.querySelector('[data-doc-err="' + panel.dataset.job + '"]');
    if (error) {
        error.textContent = job.failure || '';
        error.style.display = job.failure ? '' : 'none';
    }
}

/**
 * Polls GET /admin/documents/status while any background job is active, including jobs of documents on
 * other pages. The totals cover all documents and the rows only those on this page.
 */
async function pollIngestionStatuses() {
    const ids = Array.from(document.querySelectorAll('[data-doc-row]'), row => row.dataset.docRow);
    try {
        const res = await fetch(contextPath + 'admin/documents/status?ids=' + ids.join(','));
        if (!res.ok) throw new Error('Status unavailable');
        const {counts, documents} = await res.json();

        documents.forEach(item => {
            const statusCell = document.querySelector(`[data-doc-status-cell="${item.id}"]`);
            if (statusCell) statusCell.innerHTML = !item.job || item.status === 'INDEXED' ? renderStatusBadge(item.status) : '';
            const panel = document.querySelector('[data-job="' + item.id + '"]');
            if (panel && item.job?.state === 'DONE') panel.remove();
            else if (panel && item.job) paintJob(panel, item.job);

            const chunksEl = document.querySelector(`[data-doc-chunks="${item.id}"]`);
            if (chunksEl) chunksEl.textContent = item.chunkCount;

            const pagesEl = document.querySelector(`[data-doc-pages="${item.id}"]`);
            if (pagesEl) pagesEl.textContent = item.pageCount > 0 ? ` (${item.pageCount} واحد)` : '';

            const ocrEl = document.querySelector(`[data-doc-ocr="${item.id}"]`);
            if (ocrEl) ocrEl.style.display = item.ocrUsed ? '' : 'none';

            const errEl = document.querySelector(`[data-doc-err="${item.id}"]`);
            if (errEl && !item.job) {
                errEl.textContent = item.errorMessage || '';
                errEl.style.display = item.errorMessage ? '' : 'none';
                errEl.style.color = item.status === 'QUEUED' ? 'var(--warning)' : 'var(--danger)';
            }
        });

        const idxStat = document.getElementById('statIndexedCount');
        const qStat   = document.getElementById('statQueueCount');
        const fStat   = document.getElementById('statFailedCount');
        if (idxStat) idxStat.textContent = counts.indexed;
        if (qStat)   qStat.textContent   = counts.active;
        if (fStat)   fStat.textContent   = counts.failed;

        if (counts.active > 0) {
            setTimeout(pollIngestionStatuses, 2400);
        }
    } catch (e) { setTimeout(pollIngestionStatuses, 5000); }
}

document.addEventListener('DOMContentLoaded', () => {
    window.PcbUI.bindBulkSelect('documentsTable', 'documentBulkForm');
    document.getElementById('uploadDocForm').addEventListener('submit', startUpload);
    document.querySelectorAll('#uploadDocModal [data-close-dialog]').forEach(button =>
        button.addEventListener('click', () => { if (reloadAfterUpload && !uploading) showNewDocuments(); }));

    // Drag-and-drop file binding
    const dropzone = document.getElementById('uploadDropzone');
    const fileInput = document.getElementById('uploadFilesInput');
    if (dropzone && fileInput) {
        ['dragenter', 'dragover'].forEach(evt => {
            dropzone.addEventListener(evt, e => {
                e.preventDefault();
                dropzone.classList.add('dragover');
            });
        });
        ['dragleave', 'drop'].forEach(evt => {
            dropzone.addEventListener(evt, e => {
                e.preventDefault();
                dropzone.classList.remove('dragover');
            });
        });
        dropzone.addEventListener('drop', e => {
            if (e.dataTransfer?.files?.length) {
                addUploadFiles(e.dataTransfer.files);
            }
        });
    }

    document.querySelectorAll('[data-job]').forEach(panel =>
        paintJob(panel, {...panel.dataset, progress:panel.querySelector('progress').value}));
    if (Number(document.getElementById('statQueueCount').textContent) > 0) {
        setTimeout(pollIngestionStatuses, 1800);
    }
});

window.PcbUI.actions({
    openUploadDialog,
    editCatalog,
    openAssignDialog,
    browseFiles: (zone, event) => {
        // Opening the picker clicks the input inside this zone, which must not open it again.
        const input = document.getElementById('uploadFilesInput');
        if (event.target !== input) input.click();
    },
    addFiles: (input) => {
        addUploadFiles(input.files);
        input.value = '';
    },
    syncPriority: (select) => { select.nextElementSibling.value = select.value; },
    toggleBotChecklist: (checkbox) => toggleBotChecklist(checkbox.id, checkbox.dataset.target),
    toggleAudienceFields
});
