# وضعیت ساخت نسخه 2.5.0

- سورس Kotlin و منابع Android در آرشیو کامل قرار دارند.
- Workflow ساخت Debug APK با Java 17، Gradle 8.9 و Android SDK 35 در مسیر `.github/workflows/main.yml` قرار دارد.
- اصلاحات ساختاری شامل اعتبارسنجی OHLC، یکسان‌سازی ارتفاع plot هنگام pinch محور قیمت و مدیریت timeout سرویس Android 15 اعمال شده‌اند.
- این محیط Android SDK/Gradle قابل‌اجرا برای build نهایی ندارد؛ بنابراین APK نهایی در اینجا تأیید نشده است.
- تأیید نهایی فقط پس از اجرای موفق GitHub Actions و ایجاد Artifact `AliSadeghiTradingPro-v2.5.0-APK` انجام می‌شود.
