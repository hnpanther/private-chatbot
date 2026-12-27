/* Private chat files. The server decides which formats and sizes this group may send. */
(() => {
    'use strict';
    const ui = window.PcbUI;
    let options = null;
    let files = [];
    let watchTimer = null;

    function statusText(file) {
        if (file.bound) return 'وصل‌شده';
        if (file.busy) return 'در حال ارسال';
        const labels = {
            QUEUED: 'در صف استخراج',
            EXTRACTING: 'در حال استخراج',
            READY: 'متن آماده است',
            FAILED: 'استخراج نشد',
            QUARANTINED: 'ذخیره‌شده'
        };
        return labels[file.state] || 'ذخیره‌شده';
    }

    function watch() {
        const pending = files.some(file => file.state === 'QUEUED' || file.state === 'EXTRACTING');
        if (!pending) {
            if (watchTimer) {
                clearInterval(watchTimer);
                watchTimer = null;
            }
            return;
        }
        if (watchTimer) return;
        watchTimer = setInterval(() => refresh(), 4000);
    }

    function draftKey() {
        const name = 'pcb-draft-' + options.botId;
        let key = sessionStorage.getItem(name);
        if (!key) {
            key = crypto.randomUUID();
            sessionStorage.setItem(name, key);
        }
        return key;
    }

    function chipHost() {
        return document.getElementById('attachmentChips');
    }

    function render() {
        const host = chipHost();
        if (!host) return;
        host.replaceChildren();
        host.hidden = files.length === 0;
        for (const file of files) {
            const chip = document.createElement('span');
            chip.className = 'attachment-chip';
            const name = document.createElement('bdi');
            name.textContent = file.name;
            name.dir = 'auto';
            chip.append(name, document.createTextNode(statusText(file)));
            const image = file.format === 'PNG' || file.format === 'JPEG';
            if (image && options.canViewThumbnail && file.id && !file.busy) {
                const thumb = document.createElement('img');
                thumb.src = '/api/chat/attachments/' + encodeURIComponent(file.id) + '/thumbnail';
                thumb.alt = '';
                thumb.width = 40;
                thumb.height = 40;
                chip.append(thumb);
            }
            if (image && options.canViewOcr && file.id && file.state === 'READY' && !file.busy) {
                const ocr = document.createElement('a');
                ocr.href = '/api/chat/attachments/' + encodeURIComponent(file.id) + '/ocr';
                ocr.textContent = 'متن';
                chip.append(ocr);
            }
            const allowDownload = image ? options.canDownloadImage : options.canDownload;
            if (allowDownload && file.id && !file.busy) {
                const link = document.createElement('a');
                link.href = '/api/chat/attachments/' + encodeURIComponent(file.id) + '/download';
                link.textContent = 'دانلود';
                chip.append(link);
            }
            if (options.canAttach && file.id && !file.bound && !file.busy) {
                const remove = document.createElement('button');
                remove.type = 'button';
                remove.className = 'pcb-btn pcb-btn-icon sm';
                remove.title = 'حذف فایل';
                remove.textContent = '×';
                remove.onclick = () => removeFile(file);
                chip.append(remove);
            }
            host.append(chip);
        }
    }

    async function removeFile(file) {
        if (ui && typeof ui.confirm === 'function') {
            const ok = await ui.confirm('آیا از حذف فایل «' + (file.name || 'پیوست') + '» اطمینان دارید؟', {
                title: 'تأیید حذف فایل',
                confirmLabel: 'بله، حذف شود',
                danger: true
            });
            if (!ok) return;
        }
        const res = await fetch('/api/chat/attachments/' + encodeURIComponent(file.id), {
            method: 'DELETE',
            headers: {[options.csrfHeader]: options.csrfToken}
        });
        if (!res.ok) {
            ui.toast('حذف فایل ممکن نشد', 'error');
            return;
        }
        files = files.filter(item => item.id !== file.id);
        render();
    }

    async function upload(list) {
        const room = options.maxFiles - files.filter(file => !file.bound).length;
        const selected = Array.from(list).slice(0, Math.max(room, 0));
        if (selected.length < list.length) ui.toast('تعداد فایل این پیام از حد گروه شما بیشتر است', 'error');
        for (const file of selected) {
            const ext = (file.name.split('.').pop() || '').toLowerCase();
            if (!options.extensions.includes(ext) && !(ext === 'markdown' && options.extensions.includes('md'))) {
                ui.toast('این فرمت برای گروه شما مجاز نیست', 'error');
                continue;
            }
            if (file.size > options.maxBytes) {
                ui.toast('حجم فایل از سقف گروه شما بیشتر است', 'error');
                continue;
            }
            const placeholder = {name: file.name, busy: true};
            files.push(placeholder);
            render();
            const body = new FormData();
            body.append('chatbotId', options.botId);
            body.append('draftKey', draftKey());
            if (options.sessionId) body.append('sessionId', options.sessionId);
            body.append('file', file);
            try {
                const res = await fetch('/api/chat/attachments', {
                    method: 'POST',
                    headers: {[options.csrfHeader]: options.csrfToken},
                    body
                });
                const payload = await res.json().catch(() => ({}));
                if (!res.ok) throw new Error(payload.errorMessage || 'بارگذاری فایل رد شد');
                placeholder.id = payload.id;
                placeholder.name = payload.name;
                placeholder.format = payload.format;
                placeholder.state = payload.state;
                placeholder.busy = false;
                placeholder.bound = false;
            } catch (ex) {
                files = files.filter(item => item !== placeholder);
                ui.toast(ex.message, 'error');
            }
            render();
        }
    }

    async function refresh() {
        if (!options.botId) return;
        const params = new URLSearchParams({chatbotId: options.botId, draftKey: draftKey()});
        if (options.sessionId) params.set('sessionId', options.sessionId);
        const res = await fetch('/api/chat/attachments?' + params);
        if (!res.ok) return;
        const payload = await res.json();
        const busy = files.filter(file => file.busy && !file.id);
        files = busy.concat((payload.files || []).map(file => ({
            id: file.id, name: file.name, format: file.format, state: file.state, bound: !!file.bound, busy: false
        })));
        render();
        watch();
    }

    function start(next) {
        options = next;
        if (!options || !options.botId) return;
        const input = document.getElementById('attachFileInput');
        const button = document.getElementById('attachFileBtn');
        const card = document.querySelector('.composer-card');
        if (input) {
            input.accept = options.extensions.map(ext => '.' + ext).concat(options.extensions.includes('md') ? ['.markdown'] : []).join(',');
            input.multiple = true;
            button?.addEventListener('click', () => input.click());
            input.addEventListener('change', () => {
                upload(input.files || []);
                input.value = '';
            });
        }
        if (card && options.canAttach) {
            card.addEventListener('dragover', event => {
                event.preventDefault();
                card.classList.add('dragover');
            });
            card.addEventListener('dragleave', () => card.classList.remove('dragover'));
            card.addEventListener('drop', event => {
                event.preventDefault();
                card.classList.remove('dragover');
                upload(event.dataTransfer.files || []);
            });
        }
        refresh();
    }

    window.PcbAttachments = {
        start,
        claimIds: () => files.filter(file => file.id && !file.bound && !file.busy).map(file => file.id),
        markBound: () => {
            files.forEach(file => {
                if (file.id && !file.busy) file.bound = true;
            });
            render();
        }
    };
})();
