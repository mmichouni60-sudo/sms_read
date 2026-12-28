# Android Release: کلید ثابت و انتشار امن APK

این جریان برای ساخت نسخه‌های آزمایشی با امضای ثابت مالک است، نه تأیید آمادگی تولید یا انتشار در Google Play. کلید Debug نسخه‌های 0.1.0 تا 0.1.3 موقت بوده است. اگر همان کلید و گواهی قدیمی در اختیار نیست، اندروید نصب روی آن نسخه را به عنوان ارتقا نمی‌پذیرد. نسخه قدیمی و داده‌های آن را حذف نکنید؛ داده موجود در آن خودکار منتقل نمی‌شود. پس از نصب اولیه با کلید ثابت، همه ارتقاهای بعدی باید همان applicationId و گواهی و versionCode افزایشی را داشته باشند.

## راه‌اندازی ساده و یک‌باره (پیشنهادی)

از حساب مالک در [GitHub Codespaces پروژه](https://codespaces.new/mmichouni60-sudo/sms_read/tree/feature/phase-5-secure-sync) یک Codespace خصوصی باز کنید. در Terminal خود Codespace دستور زیر را اجرا کنید:

```bash
python3 tools/android/setup_release_key.py --publish
```

ابزار یک‌بار نام کلید (مثلاً `sms-read`) و رمز مخفی (حداقل ۱۲ کاراکتر) را می‌پرسد. محیط `android-release` را بدون تأیید دستی و فقط با محدودیت تگ انتشار ایجاد/بررسی می‌کند، گواهی را pin می‌کند و فایل رمزدار و رمز را مستقیماً با GitHub CLI در Environment Secrets ثبت می‌کند. نام انتخابی در Variable `SMS_READ_KEY_ALIAS` ثبت می‌شود. کلید داخل مخزن یا خروجی Actions قرار نمی‌گیرد. اسکریپت فقط از حساب مالک و برای همین مخزن کار می‌کند. اگر قبلاً محیط با تأیید صرفاً مالک ساخته شده باشد، همان محدودیت تگ حفظ می‌شود و فقط تأیید دستی برداشته می‌شود؛ سایر سیاست‌های موجود تغییر نمی‌کنند. بدون تأیید دستی، هر فردی که مجاز است تگ انتشار ایجاد کند ممکن است به فرایند امضا دسترسی پیدا کند؛ دسترسی نوشتن و ایجاد تگ‌های `android-v*` را فقط به افراد مورداعتماد بدهید. اگر قبلاً کلید ثبت شده باشد، آن را جایگزین نمی‌کند.

اگر دسترسی GitHub CLI در Codespace محدود بود، یک‌بار با حساب مالک وارد شوید؛ توکن را در چت وارد نکنید:

```bash
env -u GH_TOKEN -u GITHUB_TOKEN gh auth login --hostname github.com --web
env -u GH_TOKEN -u GITHUB_TOKEN python3 tools/android/setup_release_key.py --publish
```

از فایل رمزدار `$HOME/.sms-read-owner/sms-read.p12` خارج از مخزن و رمز آن پشتیبان خصوصی و جداگانه تهیه کنید. GitHub Secret قابل بازیابی به صورت متن اصلی نیست؛ Codespace را قبل از گرفتن پشتیبان حذف نکنید. اسکریپت را هم‌زمان در چند ترمینال اجرا نکنید. در صورت توقف ناقص، همان فایل اصلی را نگه دارید و اسکریپت را دوباره اجرا کنید؛ هیچ کلید جایگزین نسازید.

در پایان، ابزار تنها اگر CI همان commit موفق باشد، پیشنهاد ایجاد تگ انتشار را می‌دهد. با تأیید شما تگ ایجاد می‌شود؛ GitHub Actions به‌طور خودکار پس از موفقیت تست‌ها نسخه را امضا می‌کند. برای نسخه‌های بعد نیازی به ورود مجدد نام یا رمز کلید یا تأیید دستی انتشار ندارید؛ فقط تگ نسخه جدید روی commit آزموده‌شده ایجاد می‌شود.

## راه‌اندازی دستی (مسیر جایگزین؛ فقط مالک مخزن)

1. در GitHub مخزن `mmichouni60-sudo/sms_read` از Settings → Environments محیط `android-release` بسازید. دسترسی انتشار را به تگ‌های `android-v*` محدود کنید؛ شاخه‌های دیگر را مجاز نکنید. گزینه Required reviewers را غیرفعال نگه دارید تا انتشار به تأیید دستی نیاز نداشته باشد. همچنین ایجاد/تغییر تگ‌های انتشار را به افراد مورداعتماد محدود کنید. Secrets را فقط در همین Environment قرار دهید؛ هرگز در متن workflow یا مخزن عمومی ننویسید.
2. کلید RSA اختصاصی و بلندمدت را یک‌بار در یک محیط شخصی مورداعتماد بسازید. اگر به کامپیوتر خود دسترسی ندارید، از GitHub Codespaces شخصی استفاده کنید (مسیر `$HOME/.sms-read-owner` خارج از clone باشد). مثال Linux/Codespaces با JDK و GitHub CLI:

   ```bash
   umask 077
   mkdir -p "$HOME/.sms-read-owner"
   keytool -genkeypair -storetype PKCS12 \
     -keystore "$HOME/.sms-read-owner/sms-read.p12" \
     -alias sms-read -keyalg RSA -keysize 3072 -validity 10000 \
     -dname 'CN=SMS Read Owner'
   ```

   از رمز قوی استفاده کنید. اگر فایل موجود است، کلید جدید نسازید یا فایل موجود را جایگزین نکنید. فایل رمزدار PKCS12 و رمز آن را جداگانه در محل خصوصی امن پشتیبان‌گیری کنید. Secretهای GitHub مجدداً قابل خواندن نیستند؛ تنها نسخه پشتیبان شما قابل بازیابی است. کلید مالک را در Chat، Issue، commit، Actions artifact، خروجی ترمینال یا پوشه پروژه قرار ندهید. Codespace را پیش از پشتیبان‌گیری حذف نکنید.
3. با حساب مالک وارد GitHub CLI شوید (در صورت محدودیت توکن Codespaces، از احراز هویت مالک یا صفحه Settings استفاده کنید). برای ثبت مستقیم محتوا بدون نمایش کلید در ترمینال:

   ```bash
   gh auth status
   base64 -w0 "$HOME/.sms-read-owner/sms-read.p12" | \
     gh secret set SMS_READ_KEYSTORE_BASE64 --env android-release --repo mmichouni60-sudo/sms_read
   gh secret set SMS_READ_KEYSTORE_PASSWORD --env android-release --repo mmichouni60-sudo/sms_read
   ```

   دستور دوم رمز همان فایل را در ورودی مخفی می‌پرسد. در راه‌اندازی دستی نام مستعار `sms-read` است (یا مقدار Variable `SMS_READ_KEY_ALIAS` اگر نام سفارشی دارید). در صورت استفاده از رمز مجزای کلید، Secret اختیاری `SMS_READ_KEY_PASSWORD` نیز لازم است؛ برای PKCS12 استاندارد همان رمز keystore به کار می‌رود. اگر CLI اجازه تنظیم Secret ندارد، مالک باید در Settings محیط، Secrets را ایجاد کند. Base64 فقط کدگذاری حمل است و رمزنگاری محسوب نمی‌شود.
4. اثر انگشت عمومی گواهی (نه خود کلید) را استخراج کنید:

   ```bash
   keytool -list -v -storetype PKCS12 -keystore "$HOME/.sms-read-owner/sms-read.p12" -alias sms-read
   ```

   مقدار SHA256 گواهی را از خروجی بگیرید. در Environment `android-release` یک Variable به نام `SMS_READ_CERT_SHA256` با همین مقدار ایجاد کنید. تغییر این مقدار در ارتقاها ممنوع است مگر آنکه مهاجرت رسمی کلید اندروید طراحی و بررسی شده باشد. گواهی عمومی قابل اشتراک است؛ کلید و رمزها نه.

## تولید نسخه انتشار در Actions

- CI توسعه با کلیدهای موقت است و به Secretهای محیط انتشار دسترسی ندارد. علاوه بر بسته Debug، کاندید بدون امضا فقط پس از موفقیت تست‌های Android، Python، SQL Server و تست حفظ داده روی شبیه‌ساز منتشر می‌شود. فایل بدون امضا قابل نصب نیست.
- پس از بررسی commit و آماده بودن محیط، یک تگ دقیق مانند `android-v0.1.4` روی همان commit ایجاد و push کنید (در CLI مالک یا Codespaces). نسخه تگ باید دقیقاً با versionName برنامه یکی باشد. هرگز تگ قدیمی را جابه‌جا نکنید.

   ```bash
   git fetch origin
   git tag android-v0.1.4 <VERIFIED_COMMIT_SHA>
   git push origin refs/tags/android-v0.1.4
   ```

- اکشن مستقل **Android Release** تمام مراحل CI را دوباره روی تگ اجرا می‌کند. بدون تأیید دستی Environment، بسته همان اجرا با کلید مالک امضا می‌شود. اگر Secret، اثر انگشت، SHA-256، نسخه یا تست‌ها نامعتبر باشند، انتشار انجام نمی‌شود. Workflow dispatch تنها برای تگ انتشار عمل می‌کند؛ تا وقتی فایل workflow در شاخه اصلی نباشد از push تگ استفاده کنید.
- بسته `SMS-Read-Android-Release-android-v...` شامل `sms-read-release.apk`، اطلاعات نسخه، commit، گواهی عمومی و SHA-256 است. فقط فایل نهایی را نصب کنید. فایل کلید و رمزها در artifact قرار نمی‌گیرند. برای هر ارتقا نسخه قبلی را حفظ کنید و اثر انگشت گواهی را مقایسه کنید. در صورت خطای نصب، برنامه موجود را حذف نکنید.
- کلید واقعی فقط بعد از راه‌اندازی یک‌باره محیط توسط مالک آزمایش می‌شود. تست CI از کلید اختصاصی موقت و نسخه fixture با versionCode کمتر روی شبیه‌ساز استفاده می‌کند؛ انتقال داده از Debug قدیمی را تضمین نمی‌کند.

## امضای آفلاین (مسیر جایگزین)

کاندید امضا را از اجرای موفق CI استخراج کنید: `sms-read-signing-candidate-<commit>`. Hash فایل APK را با `SHA256SUMS` مقایسه کنید. اسکریپت `sign_android_apk.py` با Python 3.11+، JDK و Android SDK Build Tools 35.0.0 کار می‌کند. نمونه PowerShell پس از بازکردن ZIP:

```powershell
python .\sign_android_apk.py --input .\sms-read-release-unsigned.apk --output .\sms-read-release.apk --keystore "D:\SMS-Read-Keys\sms-read.p12" --build-tools "$env:LOCALAPPDATA\Android\Sdk\build-tools\35.0.0" --expected-sha256 "<SHA256_FROM_CI>" --expected-cert "<PINNED_CERT_SHA256>"
```

رمز از شما خواسته می‌شود و در خط فرمان قرار نمی‌گیرد. اسکریپت از جایگزینی فایل موجود، امضای Debug، اختلاف hash یا گواهی و خروجی نامعتبر جلوگیری می‌کند. مسیر Android SDK را متناسب با نصب خود تغییر دهید.
