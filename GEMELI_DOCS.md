# توثيق مشروع Gemeli (المرجع الكامل للتطبيق)

هذا الملف هو المرجع الكامل لتطبيق **Gemeli** (تطبيق Android Native للتحكم في راوترات الإنترنت المنزلية محلياً عبر شبكة الواي فاي)، مكتوب بحيث تقدر ترجعله في أي وقت لتعديل الواجهة، إضافة دعم لراوترات جديدة، تغيير الأيقونة، أو بناء نسخة APK جديدة.

---

## 1. نظرة عامة والمواصفات التقنية
- **اسم التطبيق:** `Gemeli`
- **Package Name:** `com.gemeli.app`
- **المنصة والحد الأدنى:** Android Native — من **Android 9 (API 28)** إلى **Android 15 (API 35)**
- **التقنية:** `Kotlin` + `Jetpack Compose` + `Material 3` + `Coroutines` + `OkHttp` + `DataStore`
- **اللغة والاتجاه:** عربي مصري عامي موحّد بالكامل مع فرض اتجاه `RTL` (`LayoutDirection.Rtl`)
- **نطاق الاتصال:** شبكة الواي فاي المحلية فقط (`Local LAN`) — بدون سيرفرات أو حسابات خارجية.

### الوظائف الأساسية
1. **الاكتشاف التلقائي للراوتر (`Auto-Detection`):** قراءة الـ Gateway الحقيقي من أندرويد وفحص بصمة الراوتر بدون اختيار يدوي.
2. **تظبيط الواي فاي:** تعديل اسم الشبكة (`SSID`)، الباسورد، إخفاء الشبكة، دعم ترددين `2.4 GHz` و `5 GHz` (للموديلات الداعمة مثل `DN8245V-56`)، نسخ الباسورد، وعرض **QR Code**.
3. **الأجهزة اللي شغالة:** عرض قائمة الأجهزة المتصلة حالياً (الاسم، الـ IP، الـ MAC، ونوع الاتصال `2.4G / 5G / سلك LAN`).
4. **تحديد عدد الأجهزة (`Max Clients`):** تحديد أقصى عدد أجهزة يُسمح لها بالاتصال بالواي فاي في نفس الوقت.
5. **رستر الراوتر (`Reboot`):** إعادة تشغيل الراوتر مع رسالة تأكيد وعدّاد متابعة.
6. **الوضع الشامل (`Smart WebView Fallback`):** فتح صفحة الراوتر الأصلية داخل التطبيق مع ملء اليوزر والباسورد المحفوظين تلقائياً لأي راوتر غير مدعوم بـ Native Driver بعد.
7. **وضع المعاينة (`Demo Preview Mode`):** محاكي داخلي لراوتر `Huawei DN8245V-56` لتجربة كل الشاشات حتى لو مش متصل بالراوتر.

---

## 2. هيكل المجلدات والملفات (Folder Structure)

```text
Gemeli/
├── GEMELI_DOCS.md                                  # هذا المرجع الشامل
├── local.properties                                # مسار Android SDK المحلي
├── settings.gradle.kts / build.gradle.kts          # إعدادات Gradle
├── gradle/libs.versions.toml                       # إصدارات المكتبات (Version Catalog)
└── app/src/
    ├── main/
    │   ├── AndroidManifest.xml                     # الصلاحيات و MainActivity (FragmentActivity)
    │   ├── res/
    │   │   ├── xml/network_security_config.xml     # السماح بالـ HTTP المحلي للراوتر فقط
    │   │   ├── drawable-nodpi/gemeli_brand_logo.png # لوجو التطبيق الرئيسي (Icon 1)
    │   │   ├── drawable/ic_launcher_background.xml # خلفية الأيقونة الأزرق الملكي
    │   │   └── mipmap-*/                           # Adaptive + PNG Launcher Icons بكل المقاسات
    │   └── java/com/gemeli/app/
    │       ├── MainActivity.kt                     # نقطة البداية + قفل البصمة عند الفتح
    │       ├── core/
    │       │   ├── security/
    │       │   │   ├── CryptoManager.kt            # تشفير AES-256-GCM عبر AndroidKeyStore
    │       │   │   ├── EncryptedCredentialStore.kt # حفظ البروفايلات والإعدادات في DataStore
    │       │   │   └── BiometricHelper.kt          # قفل البصمة / رمز الموبايل (BiometricPrompt)
    │       │   └── network/
    │       │       ├── PrivateIpGuard.kt           # حظر أي IP غير محلي (RFC1918 فقط)
    │       │       ├── WifiNetworkBinder.kt        # ربط الاتصال بشبكة الواي فاي حتى مع فتح 4G/5G
    │       │       ├── GatewayDiscovery.kt         # استخراج الـ Gateway IP تلقائياً
    │       │       └── RouterHttpClientFactory.kt  # OkHttp + CookieJar + Self-Signed TLS للراوتر فقط
    │       ├── domain/router/
    │       │   ├── RouterModels.kt                 # نماذج البيانات والنتائج
    │       │   ├── RouterCatalog.kt                # كتالوج موديلات الراوتر للاختيار وحفظه (Router Chef style)
    │       │   ├── WifiValidation.kt               # فحص الاسم/الباسورد + توليد نص QR Code
    │       │   ├── RouterDriver.kt                 # الواجهة الموحدة (Strategy Interface)
    │       │   └── RouterDetector.kt               # محرك فحص البصمة والاكتشاف التلقائي
    │       ├── data/drivers/
    │       │   ├── DriverRegistry.kt               # تسجيل وترتيب الـ Drivers
    │       │   ├── HuaweiEchoLifeDriver.kt         # Huawei EchoLife ONT (HG8245 / EG8145)
    │       │   ├── HuaweiModernDriver.kt           # Huawei WE DN8245V-56 (واجهة WE 2024) & DG8045
    │       │   ├── HuaweiLegacyDriver.kt           # Huawei HG630 V2 / HG633 / HG531
    │       │   ├── ZteModernDriver.kt              # ZTE ZXHN H168N v3.5 / H188A
    │       │   ├── ZteLegacyDriver.kt              # ZTE ZXHN H168N v3.1 / H108N
    │       │   ├── TpLinkDriver.kt                 # TP-Link Archer / TD-W
    │       │   └── DemoPreviewDriver.kt            # وضع المعاينة التفاعلي
    │       └── ui/
    │           ├── GemeliViewModel.kt              # إدارة الحالة والمنطق (MVVM)
    │           ├── navigation/GemeliNavHost.kt     # التنقل بين الشاشات
    │           ├── theme/                          # الألوان (Light/Dark) + الخطوط + الثيم
    │           ├── components/                     # SoftIconBadge, QrCodeDialog, RebootDialog
    │           └── screens/                        # discovery, login, dashboard, wifi, devices, webview, settings
    └── test/java/com/gemeli/app/
        ├── PrivateIpGuardTest.kt
        ├── WifiValidationTest.kt
        └── RouterDetectorTest.kt
```

---

## 3. المعمارية (Architecture)

```text
UI Layer (Jetpack Compose - RTL - عربي مصري)
   └── GemeliViewModel (StateFlow)
         ├── Core Security (AndroidKeyStore AES-256-GCM + DataStore + BiometricPrompt)
         ├── Core Network  (WifiNetworkBinder + GatewayDiscovery + PrivateIpGuard)
         └── Domain & Data (RouterDetector -> RouterDriver Strategy)
               ├── Native Drivers (Huawei Modern/Legacy, ZTE Modern/Legacy, TP-Link)
               ├── DemoPreviewDriver (وضع المعاينة)
               └── SmartWebViewScreen (الوضع الشامل لأي راوتر تاني)
```

---

## 4. آلية الاكتشاف التلقائي للراوتر (`RouterDetector`)
عند فتح التطبيق:
1. يربط `WifiNetworkBinder` الاتصال بشبكة الواي فاي النشطة (`TRANSPORT_WIFI`) لتجنب توجيه طلبات `192.168.1.1` عبر الداتا (`4G/5G`) على أندرويد 9+.
2. يقرأ `GatewayDiscovery` عنوان الـ Default IPv4 Gateway من `ConnectivityManager.getLinkProperties()` (مثل `192.168.1.1` أو `192.168.0.1`).
3. يرسل `RouterDetector` فحوصات خفيفة على:
   - `/` (صفحة الدخول والـ Headers و `<title>`)
   - `/api/system/HostInfo` (أجهزة Huawei الحديثة مثل `DN8245V-56`)
   - `/common_page/login.lp` و `/getpage.gch` (أجهزة ZTE)
4. يمر على قائمة `DriverRegistry.createNativeDrivers()` بالترتيب ويختار أول Driver يرجّع `matches(probe) == true`.
5. إذا لم يتطابق أي Driver، يفعّل تلقائياً **الوضع الشامل (`fallback_webview`)** مع زر **"اكتب البيانات لوحدك"** الذي يملأ حقول الدخول باليوزر والباسورد المحفوظين.

---

## 5. إزاي تضيف Driver جديد لراوتر قديم أو مختلف؟
1. اطلب من صاحبك يدخل على صفحة **الإعدادات** في Gemeli ويدوس على:
   **"ابعت معلومات الراوتر للدعم (من غير باسورد)"** — ده بينسخ تقرير تشخيص آمن (بدون أي باسورد أو Cookies) فيه العنوان والـ Headers وأكواد HTML التعريفية.
2. أنشئ كلاس جديد داخل `app/src/main/java/com/gemeli/app/data/drivers/` يطبق واجهة `RouterDriver`:
   - `matches(probe)`: اكتب الشرط اللي يميز صفحة الراوتر ده.
   - `extractModelName(probe)`: استخرج اسم الموديل للعرض.
   - نفّذ `login` و `getWifiConfigs` و `updateWifiConfig` و `getConnectedDevices` و `setMaxClients` و `reboot`.
3. سجّل الكلاس الجديد في `DriverRegistry.createNativeDrivers()` في المكان المناسب حسب الأولوية.
4. أضف اختبار وحدة (Unit Test) في `RouterDetectorTest.kt` باستخدام `MockWebServer`.

---

## 6. نموذج الأمان والخصوصية (Security Model)
- **تشفير البيانات محلياً:** كل راوتر بيتحفظ بملف مستقل في `DataStore`، والباسورد بيتشفر بـ `CryptoManager` باستخدام مفتاح **AES-256-GCM** داخل **Android Keystore** (Hardware-backed، مع IV عشوائي 12-byte لكل عملية).
- **حماية الشبكة (`PrivateIpGuard`):** أي طلب HTTP/HTTPS بيعدي على Interceptor يمنع إرسال أي طلب إلا لـ IP خاص (`192.168.x.x` أو `10.x.x.x` أو `172.16-31.x.x`) ومطابق للـ Gateway المحلي فقط.
- **Self-Signed TLS و TLS 1.0/1.1 محلي فقط:** لو الراوتر شغال بـ HTTPS محلي بشهادة غير موثقة أو ببروتوكول قديم (`TLSv1` / `TLSv1.1` في الراوترات القديمة)، `RouterHttpClientFactory` بيفعّلها حصراً لـ IP الراوتر المحلي (`RFC1918`) وممنوعة تماماً لأي عنوان خارجي.
- **قفل البصمة:** اختياري من الإعدادات عبر `BiometricPrompt`.

---

## 7. دليل تعديل الواجهة والأيقونة (UI & Icon Guide)
- **الألوان والثيم:** موجودة في `app/src/main/java/com/gemeli/app/ui/theme/Color.kt` و `Theme.kt`. اللون الأساسي الحالي: أزرق ملكي `#2563EB` في الوضع الفاتح و `#60A5FA` في الوضع الغامق، وبيتبع نظام الموبايل تلقائياً (`ThemeMode.SYSTEM`).
- **أيقونة التطبيق واللوجو الداخلي (Icon 1):**
  - الصورة الأساسية للوجو والأيقونة: `app/src/main/res/drawable-nodpi/gemeli_brand_logo.png` (512×512 PNG — مستخدمة أيضاً جوه التطبيق عبر مكون `GemeliBrandLogo`).
  - أيقونات اللانشر بكل المقاسات (`mdpi` إلى `xxxhdpi`): داخل مجلدات `app/src/main/res/mipmap-*/ic_launcher.png` و `ic_launcher_round.png`.
  - خلفية الأيقونة المتكيفة: `app/src/main/res/drawable/ic_launcher_background.xml`.
  - **لتغيير الأيقونة لاحقاً:** استبدل `gemeli_brand_logo.png` وملفات `mipmap-*/ic_launcher*.png` وأعد بناء الـ APK بدون أي تعديل في الكود.

---

## 8. أوامر البناء والاختبار (Build & Test Commands)
افتح Terminal / PowerShell داخل مجلد المشروع `Gemeli`:

- **تشغيل اختبارات الوحدة (Unit Tests):**
  ```powershell
  .\gradlew.bat testDebugUnitTest
  ```
- **بناء ملف الـ APK التجريبي (Debug APK):**
  ```powershell
  .\gradlew.bat assembleDebug
  ```
  مسار الـ APK الناتج:
  `app\build\outputs\apk\debug\app-debug.apk`
- **بناء نسخة Release للتوزيع:**
  اضبط متغيرات البيئة `GEMELI_SIGNING_STORE_FILE` و`GEMELI_SIGNING_STORE_PASSWORD` و`GEMELI_SIGNING_KEY_ALIAS` و`GEMELI_SIGNING_KEY_PASSWORD` باستخدام مفتاح توقيع الإصدار المنشور السابق، عشان Android يقبل التحديث فوقه.
  ```powershell
  .\gradlew.bat testReleaseUnitTest assembleRelease
  ```
  مسار الـ APK الموقّع: `app\build\outputs\apk\release\app-release.apk`.
