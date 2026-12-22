/** Private attachments page: bulk selection and the retention warning. */
document.addEventListener('DOMContentLoaded', () => {
    window.PcbUI.bindBulkSelect('attachmentsTable', 'attachmentBulkForm');
    document.getElementById('retentionForm').addEventListener('submit', (event) => {
        const days = Number(document.getElementById('retentionDays').value);
        if (days > 0 && !window.confirm('پیوست‌های همهٔ کاربران که بیش از ' + days.toLocaleString('fa-IR')
                + ' روز از بارگذاری آن‌ها گذشته برای همیشه حذف می‌شوند. ادامه می‌دهید؟')) {
            event.preventDefault();
        }
    });
});
