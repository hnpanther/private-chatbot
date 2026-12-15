```scss
flowchart TD
    Start([شروع فرآیند نصب]) --> Step1[دریافت سرویس از فرم 'برگ توزین' در راهکاران]
    Step1 --> CheckOS[بررسی نوع سیستم: 32 یا 64 بیتی]
    CheckOS --> InstallNET[نصب .NET Core 6 و .NET Desktop Runtime]
    InstallNET --> OldService[حذف سرویس قدیمی باسکول]
    OldService --> RunInstaller[اجرای SgWeighingInstall.exe]

    RunInstaller --> CheckModel{آیا باسکول پیشرفته<br>یا مدل TBaskoolBaseDevice1-4؟}

    CheckModel -- بله --> CopyFile[کپی فایل DevicePatternSettings<br>به مسیر net6.0]
    CopyFile --> RegisterService
    CheckModel -- خیر --> RegisterService[ثبت سرویس جدید]

    RegisterService --> VerifyService[بررسی در services.msc<br>نام: newSgWeighingService]
    VerifyService --> StartService{آیا خطا در ثبت وجود دارد؟}

    StartService -- خیر --> Finalize[توقف و اجرا مجدد سرویس از طریق<br>مدیریت سرویس باسکول]
    StartService -- بلیه --> FixCmd[اجرای دستور sc create در CMD<br>با جایگزینی مسیر دقیق]
    FixCmd --> Finalize

    Finalize --> End([فرآیند تکمیل و آماده‌سازی])

    style Start fill:#f9f,stroke:#333
    style End fill:#9f9,stroke:#333
    style CheckModel fill:#ff9,stroke:#333
    style FixCmd fill:#f96,stroke:#333
```
