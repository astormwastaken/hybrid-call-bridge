# Hybrid Call Bridge (انتقال تماس و پیامک بین دو گوشی اندرویدی)

> **🤖 بلد نیستید کدنویسی یا تنظیمات فنی انجام دهید؟ هیچ مشکلی نیست!**
> فایل **[`AI.md`](AI.md)** دقیقاً برای شما ساخته شده است. کافیست این پروژه را دانلود کنید، فایل `AI.md` را به **هر هوش مصنوعی** (مثل ChatGPT، Claude، Gemini، Antigravity و...) بدهید و بگویید:
> *«فایل `AI.md` را بخوان و مرحله‌به‌مرحله با حوصله کمکم کن این برنامه را روی دو گوشی‌ام (حتی اگر شیائومی یا مدل دیگری باشند) نصب و اجرا کنم.»*

این پروژه یک پل ارتباطی هیبریدی (Wi-Fi TCP + Bluetooth RFCOMM) بین دو گوشی اندرویدی است تا بتوانید **تماس‌ها و پیامک‌های سیم‌کارتِ گوشی میزبان (Host — مثل Samsung Galaxy S8+ یا گوشی قدیمی‌تر)** را به‌صورت کاملاً بومی روی **گوشی کلاینت (Client — مثل Samsung Galaxy S25/S26)** دریافت و پاسخ دهید.

---

## قابلیت‌ها

- **رابط تماس بومی One UI روی S26:** تماس‌های ورودی و خروجی از طریق `BridgeConnectionService` (به‌عنوان `CallProvider`) ثبت می‌شوند؛ یعنی صفحه تماس بومی سامسونگ نمایش داده می‌شود، روی ساعت هوشمند زنگ می‌خورد و تمام تماس‌ها با وضعیت دقیق (**پاسخ‌داده‌شده**، **ردشده / Declined**، **بی‌پاسخ / Missed**) در **Call Log** گوشی کلاینت ذخیره می‌شوند.
- **انتخاب خروجی صدا در حین تماس:** تغییر مسیر صدا از داخل صفحه تماس بومی S26 به **ایرباد/هدفون بلوتوثی**، **ساعت هوشمند**، **اسپیکر** یا **گوشی** به‌صورت خودکار اعمال می‌شود (`onCallAudioStateChanged` + `setCommunicationDevice`).
- **صدای دوطرفه واقعی بدون اسپیکر و بدون میکروفون گوشی میزبان:**
  - صدای طرف مقابل از طریق `VOICE_DOWNLINK@16000Hz` (با مجوز سیستمی `CAPTURE_AUDIO_OUTPUT`) از گوشی میزبان به کلاینت استریم می‌شود.
  - صدای میکروفون کلاینت از طریق پارامتر سخت‌افزاری **`spectro=on`** در HAL اگزینوس 8895 مستقیماً به مسیر `AP Rx -> CP Tx` (خط تماس سیم‌کارت) تزریق می‌شود، بدون اینکه اسپیکر یا میکروفون S8+ در تماس دخالت داشته باشند.
- **انتقال هیبریدی خودکار:** در صورت در دسترس بودن شبکه محلی از **Wi-Fi TCP (با NSD)** استفاده می‌کند و در غیر این صورت به‌صورت خودکار به **Bluetooth RFCOMM** سوئیچ می‌شود.
- **ارسال و دریافت پیامک (SMS):** مشاهده پیامک‌های دریافتی S8+ و ارسال پاسخ از روی S26.

---

## ساختار پروژه

| ماژول / مسیر | توضیح |
|---|---|
| `host-s8/` | اپلیکیشن میزبان برای گوشی دارای سیم‌کارت (Samsung Galaxy S8+، اندروید 9، اگزینوس 8895) |
| `client-s26/` | اپلیکیشن کلاینت با رابط Compose و سرویس `BridgeConnectionService` برای دریافت بومی تماس‌ها |
| `shared/` | پروتکل کنترل (`ControlMsg`)، فریم‌بندی بسته‌ها (`PacketFramer`) و تنظیمات صدا (`AudioConfig`) |
| `scripts/watch_logs.sh` | اسکریپت مشاهده هم‌زمان لاگ‌های هر دو گوشی از طریق ADB |
| `docs/ARCHITECTURE.md` | مستندات فنی معماری پروژه و نحوه مسیریابی صدا |

---

## پیش‌نیازها

1. **گوشی میزبان (Galaxy S8+ / `SM-G955F`):**
   - روت‌شده با **Magisk** (برای نصب `host-s8` به‌عنوان برنامه سیستمی `priv-app` جهت دریافت مجوز `CAPTURE_AUDIO_OUTPUT`).
2. **گوشی کلاینت (Galaxy S26):**
   - اندروید 14+ (حداقل `minSdk = 34`).
   - اعطای دسترسی‌های `READ_PHONE_STATE`، `READ_PHONE_NUMBERS`، `CALL_PHONE`، `RECORD_AUDIO` و `BLUETOOTH_CONNECT`.
   - فعال بودن `PhoneAccount` مربوط به `BridgeConnectionService` در سیستم Telecom.
3. **اتصال بلوتوث (Pair) بین دو گوشی** برای حالت Bluetooth RFCOMM یا اتصال به یک شبکه Wi-Fi مشترک.

---

## ساخت و نصب

### ۱. ساخت APKها
```bash
gradle :host-s8:assembleDebug :client-s26:assembleDebug
```

### ۲. نصب روی کلاینت (S26)
```bash
adb -s <S26_SERIAL> install -r client-s26/build/outputs/apk/debug/client-s26-debug.apk
adb -s <S26_SERIAL> shell pm grant com.bridge.client android.permission.READ_PHONE_STATE
adb -s <S26_SERIAL> shell pm grant com.bridge.client android.permission.READ_PHONE_NUMBERS
adb -s <S26_SERIAL> shell pm grant com.bridge.client android.permission.CALL_PHONE
adb -s <S26_SERIAL> shell cmd telecom set-phone-account-enabled com.bridge.client/com.bridge.client.BridgeConnectionService s8_bridge_provider 0
```

### ۳. نصب روی میزبان روت‌شده (S8+) به‌عنوان `priv-app`
برای اینکه `host-s8` مجوز `CAPTURE_AUDIO_OUTPUT` را دریافت کند، باید از طریق ماژول Magisk در `/system/priv-app/HybridCallHost/` قرار بگیرد و کانتکست SELinux آن `system_file` باشد:

```bash
adb -s <S8_SERIAL> push host-s8/build/outputs/apk/debug/host-s8-debug.apk /data/local/tmp/host-s8-debug.apk
adb -s <S8_SERIAL> shell "su -c '
MOD=/data/adb/modules/hybrid-call-host
mkdir -p \$MOD/system/priv-app/HybridCallHost \$MOD/system/etc/permissions
cp /data/local/tmp/host-s8-debug.apk \$MOD/system/priv-app/HybridCallHost/HybridCallHost.apk
cat > \$MOD/module.prop << \"EOF\"
id=hybrid-call-host
name=HybridCallBridge Host (priv-app)
version=v1.0
versionCode=1
author=HybridCallBridge
description=Installs HybridCallBridge Host as a privileged system app with CAPTURE_AUDIO_OUTPUT.
EOF
cat > \$MOD/system/etc/permissions/privapp-permissions-com.bridge.host.xml << \"EOF\"
<?xml version=\"1.0\" encoding=\"utf-8\"?>
<permissions>
    <privapp-permissions package=\"com.bridge.host\">
        <permission name=\"android.permission.CAPTURE_AUDIO_OUTPUT\"/>
    </privapp-permissions>
</permissions>
EOF
chmod 0755 \$MOD \$MOD/system \$MOD/system/priv-app \$MOD/system/priv-app/HybridCallHost \$MOD/system/etc \$MOD/system/etc/permissions
chmod 0644 \$MOD/module.prop \$MOD/system/priv-app/HybridCallHost/HybridCallHost.apk \$MOD/system/etc/permissions/privapp-permissions-com.bridge.host.xml
chcon -R u:object_r:system_file:s0 \$MOD/system
'"
adb -s <S8_SERIAL> reboot
```

پس از ریستارت، مجوزهای زمان اجرا را روی S8+ فعال کنید:
```bash
for p in READ_PHONE_STATE READ_CALL_LOG ANSWER_PHONE_CALLS CALL_PHONE RECEIVE_SMS SEND_SMS RECORD_AUDIO; do
  adb -s <S8_SERIAL> shell pm grant com.bridge.host "android.permission.$p"
done
```

---

## روش استفاده

1. روی **S8+** برنامه **HybridCallBridge Host** را باز کنید، مطمئن شوید گزینه **Use Root VOICE_CALL** روشن است و **Start Host Service** را بزنید.
2. روی **S26** برنامه **HybridCallBridge Client** را باز کنید و از لیست کشویی، دستگاه **S8+** را انتخاب کنید تا اتصال برقرار شود (وضعیت اتصال به `Wi-Fi TCP` یا `Bluetooth RFCOMM` تغییر می‌کند).
3. هنگام تماس ورودی، صفحه تماس بومی روی S26 ظاهر می‌شود و می‌توانید با گوشی، ساعت یا ایرباد بلوتوثی صحبت کنید.

---

## عیب‌یابی و مشاهده لاگ‌ها

برای دیدن لاگ‌های هر دو گوشی به‌صورت هم‌زمان:
```bash
./scripts/watch_logs.sh --clear
```

- اگر روی S26 صفحه تماس بومی باز نشد، با دستور زیر فعال بودن `PhoneAccount` را بررسی کنید:
  ```bash
  adb -s <S26_SERIAL> shell "dumpsys telecom | grep BridgeConnectionService"
  ```
- اگر روی S8+ صدای طرف مقابل به S26 نمی‌رسد، مطمئن شوید `CAPTURE_AUDIO_OUTPUT: granted=true` است:
  ```bash
  adb -s <S8_SERIAL> shell "dumpsys package com.bridge.host | grep CAPTURE_AUDIO_OUTPUT"
  ```
