# مستندات فنی و معماری Hybrid Call Bridge

این سند جزئیات پیاده‌سازی، جریان کنترل تماس، انتقال صدا و دلیل نیاز به دسترسی روت در گوشی میزبان را توضیح می‌دهد.

---

## ۱. لایه انتقال (Transport Layer)

- **ماژول `shared`:**
  - `PacketFramer`: پیام‌ها را به دو نوع فریم دسته‌بندی می‌کند:
    - فریم‌های کنترلی (`ControlMsg` با JSON): `IncomingCall`، `CallStateChanged`، `CommandAnswer`، `CommandEnd`، `CommandDial`، `SmsReceived`، `CommandSendSms` و `Heartbeat`.
    - فریم‌های صوتی خام PCM 16-bit مونو با نرخ نمونه‌برداری `16000Hz` (فریم‌های ۲۰ میلی‌ثانیه‌ای، `640` بایت).
  - **مکانیزم هیبریدی (`HybridTransportClient` / `HostTransportServer`):**
    - ابتدا از طریق **NSD** (`_s8call._tcp`) سرویس Wi-Fi TCP را کشف و متصل می‌شود.
    - اگر Wi-Fi در دسترس نباشد، به **Bluetooth RFCOMM** متصل می‌ماند و بدون قطع شدن سرویس، در پس‌زمینه وضعیت اتصال را مدیریت می‌کند.

---

## ۲. یکپارچه‌سازی بومی با Telecom در کلاینت (`client-s26`)

در اندروید، اگر برنامه فقط از `androidx.core.telecom` (حالت `SelfManaged`) استفاده کند، رابط تماس بومی سامسونگ (`com.samsung.android.incallui`) تماس را نمایش نمی‌دهد و سیستم آن را در Call Log ثبت نمی‌کند.

برای حل این مشکل:
1. **`BridgeConnectionService`:** یک `ConnectionService` با قابلیت `PhoneAccount.CAPABILITY_CALL_PROVIDER` ثبت می‌شود.
2. **`TelecomBridge`:** تماس‌های ورودی (`addNewIncomingCall`) و خروجی (`placeCall`) را ابتدا به `BridgeConnectionService` می‌فرستد تا One UI تماس را مانند تماس عادی سیم‌کارت مدیریت کند.
3. **ثبت دقیق وضعیت در Call Log:**
   - پاسخ کاربر (`onAnswer`) ← وضعیت `ACTIVE`.
   - رد تماس توسط کاربر (`onReject` یا قطع در حالت `RINGING`) ← `DisconnectCause.REJECTED` (ثبت به‌عنوان تماس ردشده).
   - قطع تماس توسط تماس‌گیرنده پیش از پاسخ (`REMOTE` در حالت `RINGING`) ← `DisconnectCause.MISSED` (ثبت به‌عنوان تماس بی‌پاسخ).
   - قطع تماس پس از مکالمه ← `DisconnectCause.LOCAL` یا `DisconnectCause.REMOTE`.
4. **مسیریابی بلوتوث و خروجی صدا:**
   - متد `onCallAudioStateChanged` تغییر مسیر انتخاب‌شده در رابط تماس بومی (گوشی، اسپیکر، هندزفری سیمی یا دستگاه بلوتوثی مثل Galaxy Buds / Watch) و وضعیت Mute را دریافت کرده و در `ClientAudioEngine.applyTelecomAudioRoute` روی `AudioManager.setCommunicationDevice` اعمال می‌کند.
5. **مجوز ضبط صدا در پس‌زمینه (اندروید 14+):**
   - سرویس `ClientService` با نوع `foregroundServiceType="phoneCall|connectedDevice|microphone"` اجرا می‌شود تا هنگام قفل بودن صفحه یا نمایش رابط تماس بومی، `AudioRecord` خروجی سکوت (`0`) ندهد.

---

## ۳. معماری صوتی در میزبان روت‌شده (`host-s8`)

در گوشی **Samsung Galaxy S8+ (Exynos 8895، اندروید 9)**، هنگام برقراری تماس سیم‌کارت (`MODE_IN_CALL`)، پردازنده صوتی ABOX میکروفون سخت‌افزاری را منحصراً به مودم سلولار متصل می‌کند؛ به همین دلیل:
- برنامه‌های عادی (بدون روت) هنگام باز کردن `AudioRecord` با منابع `MIC` یا `VOICE_COMMUNICATION` با خطای `AudioFlinger: read failed: framesRead=-61` (`-ENODATA`) مواجه می‌شوند.
- همچنین Android اجازه تزریق مستقیم صدای `AudioTrack` به مسیر ارسال تماس (`CP Tx`) را به برنامه‌های عادی نمی‌دهد.

### راه‌حل پیاده‌سازی‌شده در `HostAudioEngine`

1. **دریافت صدای تماس‌گیرنده (Downlink → S26):**
   - با نصب `host-s8` در مسیر `/system/priv-app/HybridCallHost/` از طریق ماژول Magisk و تعریف فایل `privapp-permissions-com.bridge.host.xml`، مجوز سیستمی `android.permission.CAPTURE_AUDIO_OUTPUT` به برنامه داده می‌شود.
   - `HostAudioEngine` وجود این مجوز را بررسی کرده و با منبع **`VOICE_DOWNLINK@16000Hz`** (و در صورت نیاز `VOICE_CALL`) صدای خالص طرف مقابل را بدون اکو ضبط و به کلاینت ارسال می‌کند.

2. **ارسال صدای S26 به خط تماس بدون اسپیکر و میکروفون S8+ (S26 → Uplink):**
   - در درایور صوتی `audio.primary.universal8895.so` (مربوط به Exynos 8895)، مسیر میکسر سخت‌افزاری زیر وجود دارد:
     - مسیر `call_spectro` در `/system/etc/mixer_paths.xml`: اتصال **`ABOX NSRC1`** به **`UAIF1`** (یعنی مسیر `AP Rx -> CP Tx`).
   - هنگام شروع تماس (`OFFHOOK`)، `HostAudioEngine` دستور `audioManager.setParameters("spectro=on")` را اجرا کرده، اسپیکر را خاموش (`isSpeakerphoneOn = false`) و صدای گوشی S8+ را به حداقل می‌رساند تا صدای S26 مستقیماً وارد خط تماس شود و میکروفون S8+ در مکالمه دخالت نکند.
   - پس از پایان تماس (`IDLE`)، `spectro=off` و سطح صدای قبلی بازیابی می‌شوند.
