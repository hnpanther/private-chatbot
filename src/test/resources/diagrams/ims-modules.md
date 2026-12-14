```sql
graph TD
    %% تعریف استایل‌ها برای دسته‌بندی ماژول‌ها
    classDef process fill:#e3f2fd,stroke:#1565c0,stroke-width:2px;
    classDef decision fill:#fff8e1,stroke:#f57f17,stroke-width:2px,stroke-dasharray: 5 5;
    classDef endnode fill:#e8f5e9,stroke:#2e7d32,stroke-width:2px;
    classDef imsmodule fill:#f3e5f5,stroke:#7b1fa2,stroke-width:2px;

    Start([شروع: ورود به سامانه IMS]) --> Auth[احراز هویت و ورود]
    Auth --> Dashboard[داشبورد مدیریتی و گزارش‌های کلی]

    subgraph "ماژول‌های اصلی IMS"
        direction TB
        Sub1[ماژول نگهداری و تعمیرات CMMS]
        Sub2[ماژول کنترل عدم انطباق و بهبود]
        Sub3[ماژول اسناد و مدارک EDMS]
        Sub4[ماژول ممیزی و پایش]
    end

    Dashboard --> Sub1
    Dashboard --> Sub2
    Dashboard --> Sub3
    Dashboard --> Sub4

    subgraph "روند نگهداری و تعمیرات (CMMS)"
        direction TB
        WorkOrder[دریافت دستور کار] --> Plan[برنامه‌ریزی و تهیه قطعات]
        Plan --> Check{تجهیزات در دسترس؟}
        Check -- بله --> Execute[انجام عملیات تعمیر]
        Check -- خیر --> Procure[خرید قطعه جدید]
        Procure --> Execute
        Execute --> Record[ثبت سوابق و هزینه]
        Record --> Archive[آرشیو در اسناد EDMS]
    end

    subgraph "روند کنترل عدم انطباق"
        direction TB
        Find[شناسایی عدم انطباق] --> Register[ثبت در ماژول عدم انطباق]
        Register --> Analyze{تحلیل ریشه‌ای}
        Analyze -- ریشه‌یابی --> Root[تعیین ریشه اصلی]
        Root --> Action[تعیین اقدام اصلاحی/پیشگیرانه]
        Action --> Verify{بررسی اثربخشی}
        Verify -- موفق --> Close[بستن پرونده و گزارش]
        Verify -- ناموفق --> ReAction[اقدام مجدد]
        ReAction --> Action
    end

    subgraph "یکپارچگی و خروجی"
        direction TB
        AllData[تجمیع داده‌ها از CMMS و ممیزی] --> Report[تولید گزارش‌های مدیریتی]
        Report --> Decision[تصمیم‌گیری استراتژیک]
        Report --> KPI[نمایش شاخص‌های کلیدی عملکرد]
    end

    Start --> Auth --> Dashboard
    Dashboard --> Sub1 --> WorkOrder
    Dashboard --> Sub2 --> Find
    Dashboard --> Sub4 --> Check

    %% اتصال ماژول‌ها به یکدیگر
    Record --> Sub3
    Close --> Sub3
    AllData --> Report

    %% اعمال کلاس‌ها
    class Start,EndNode endnode;
    class Auth,Dashboard,WorkOrder,Plan,Execute,Record,AllData,Report,Decision,KPI process;
    class Check,Analyze,Verify,EndNode decision;
    class Sub1,Sub2,Sub3,Sub4 imsmodule;
```
