/** Private attachments page: bulk selection and the retention warning. */
document.addEventListener('DOMContentLoaded', () => {
    window.PcbUI.bindBulkSelect('attachmentsTable', 'attachmentBulkForm');
    const retentionForm = document.getElementById('retentionForm');
    retentionForm?.addEventListener('submit', (event) => {
        if (retentionForm.dataset.pcbConfirmed === '1') {
            delete retentionForm.dataset.pcbConfirmed;
            return;
        }
        const days = Number(document.getElementById('retentionDays').value);
        if (days > 0) {
            event.preventDefault();
            const msg = 'پیوست‌های همهٔ کاربران که بیش از ' + days.toLocaleString('fa-IR')
                + ' روز از بارگذاری آن‌ها گذشته برای همیشه حذف می‌شوند. ادامه می‌دهید؟';
            window.PcbUI.confirm(msg, { title: 'تأیید پاک‌سازی خودکار', confirmLabel: 'بله، ذخیره و اعمال شود', danger: true })
                .then((ok) => {
                    if (!ok) return;
                    retentionForm.dataset.pcbConfirmed = '1';
                    retentionForm.requestSubmit();
                });
        }
    });
});
