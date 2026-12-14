```css
flowchart TD
    Start[شروع: شناسایی عدم انطباق] --> Register[ثبت عدم انطباق در ماژول<br/>فرصت‌بهنی و عدم انطباق]
    Register --> Analyze{تحلیل ریشه‌ای و<br/>ارزیابی ریسک}

    Analyze -- نیازمند بررسی --> Risk[اجرای تحلیل ریسک]
    Risk --> Analyze

    Analyze -- تعیین اقدام --> DefineAction[تعیین اقدام اصلاحی/پیشگیرانه<br/>و تخصیص مسئول و زمان]

    DefineAction --> Execute[اجرای اقدام توسط مسئول<br/>و بارگذاری مدارک]
    Execute --> Verify{ارزیابی اثربخشی<br/>توسط مدیر/ممیز}

    Verify -- اثربخش --> Close[بستن پرونده و ثبت در گزارش‌ها]
    Verify -- ناقص یا نامؤثر --> RepeatAction[بازگشت به مرحله اجرای اقدام]
    RepeatAction --> Execute

    Close --> Dashboard[انتشار در داشبورد<br/>و گزارش‌های IMS]

    style Start fill:#e1f5fe,stroke:#01579b,stroke-width:2px
    style Register fill:#fff9c4,stroke:#fbc02d,stroke-width:2px
    style Analyze fill:#e8f5e9,stroke:#2e7d32,stroke-width:2px
    style DefineAction fill:#fce4ec,stroke:#c2185b,stroke-width:2px
    style Execute fill:#fff9c4,stroke:#fbc02d,stroke-width:2px
    style Verify fill:#e1f5fe,stroke:#0277bd,stroke-width:2px
    style Close fill:#f3e5f5,stroke:#7b1fa2,stroke-width:2px
    style Dashboard fill:#e0f2f1,stroke:#00695c,stroke-width:2px
```
