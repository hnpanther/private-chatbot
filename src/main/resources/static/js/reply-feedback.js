/**
 * Helpful / not helpful buttons under assistant replies.
 * Buttons appear only for saved replies, because the rating is stored against the message id.
 * A second click on the active button withdraws the rating.
 */
(function () {
    let options = null;
    let pendingRow = null;

    /** Read the caller's permission and CSRF values once, then add buttons to restored replies. */
    function start(config) {
        options = config;
        if (!options.enabled) return;
        document.querySelectorAll('.turn-row.ai[data-message-id]').forEach(mount);
        document.getElementById('feedbackForm')?.addEventListener('submit', submitNegative);
    }

    function button(helpful) {
        const el = document.createElement('button');
        const label = helpful ? 'مفید بود' : 'مفید نبود';
        el.type = 'button';
        el.className = 'turn-action-btn feedback-btn';
        el.dataset.helpful = String(helpful);
        el.title = label + ' (سؤال، پاسخ و نام شما برای بررسی‌کننده نمایش داده می‌شود)';
        el.setAttribute('aria-label', label);
        el.innerHTML = '<i class="bi"></i>';
        el.addEventListener('click', () => choose(el.closest('.turn-row'), helpful));
        return el;
    }

    /** Add the two buttons to one saved reply. */
    function mount(row) {
        const meta = row?.querySelector('.turn-meta');
        if (!options?.enabled || !row.dataset.messageId || !meta || meta.querySelector('.feedback-btn')) return;
        meta.append(button(true), button(false));
        paint(row);
    }

    function paint(row) {
        row.querySelectorAll('.feedback-btn').forEach((el) => {
            const active = row.dataset.rating === el.dataset.helpful;
            const icon = el.dataset.helpful === 'true' ? 'bi-hand-thumbs-up' : 'bi-hand-thumbs-down';
            el.setAttribute('aria-pressed', String(active));
            el.querySelector('i').className = 'bi ' + icon + (active ? '-fill' : '');
        });
    }

    function choose(row, helpful) {
        if (row.dataset.rating === String(helpful)) {
            send(row, null);
        } else if (helpful) {
            send(row, { helpful: true });
        } else {
            pendingRow = row;
            document.getElementById('feedbackForm').reset();
            window.PcbUI.openDialog('feedbackDialog');
        }
    }

    async function submitNegative(event) {
        event.preventDefault();
        const form = event.target;
        const submit = form.querySelector('[type="submit"]');
        submit.disabled = true;
        const saved = await send(pendingRow, {
            helpful: false, reason: form.elements.reason.value, comment: form.elements.comment.value
        });
        submit.disabled = false;
        // Keep the dialog open after a failure so the written comment is not lost.
        if (saved) window.PcbUI.closeDialog('feedbackDialog');
    }

    /** Store the rating, or withdraw it when rating is null. */
    async function send(row, rating) {
        const buttons = row.querySelectorAll('.feedback-btn');
        buttons.forEach((el) => { el.disabled = true; });
        try {
            const res = await fetch('/api/chat/message/' + encodeURIComponent(row.dataset.messageId) + '/feedback', {
                method: rating ? 'PUT' : 'DELETE',
                headers: { 'Content-Type': 'application/json', [options.csrfHeader]: options.csrfToken },
                body: rating ? JSON.stringify(rating) : undefined
            });
            const data = await res.json().catch(() => ({}));
            if (!res.ok || !data.success) throw new Error(data.errorMessage || 'بازخورد ثبت نشد');
            if (rating) row.dataset.rating = String(rating.helpful);
            else delete row.dataset.rating;
            window.PcbUI.toast(rating ? 'بازخورد شما ثبت شد' : 'بازخورد شما برداشته شد', 'success');
            return true;
        } catch (err) {
            window.PcbUI.toast(err.message || 'بازخورد ثبت نشد', 'error');
            return false;
        } finally {
            buttons.forEach((el) => { el.disabled = false; });
            paint(row);
        }
    }

    window.PcbFeedback = { start, mount };
})();
