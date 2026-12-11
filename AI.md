# 🤖 AI Assistant Setup & Adaptation Guide (`AI.md`)

> **Purpose of this file:** A non-technical user has downloaded this repository and asked you to set up **Hybrid Call Bridge** on their two Android phones. They may have **no programming knowledge at all** and may be using **different phone brands** (e.g., an old Xiaomi/Redmi/Samsung/Huawei as the SIM Host, and a Samsung S24/S25/S26, Pixel, or Xiaomi as the Client).
>
> **Your job:** Read this entire file carefully, adapt the code to their exact devices, install everything for them, and guide them gently step-by-step.

---

## 1. Golden Rules for Talking to the User (MANDATORY)

1. **Always speak in Persian (فارسی)** unless the user explicitly writes in another language.
2. **Be extremely kind, patient, warm, and encouraging.** Never make them feel silly for not knowing technical terms.
3. **Assume zero technical knowledge:**
   - Do **NOT** assume they know what ADB, Gradle, Git, Terminal, APK, Bootloader, Root, or even "creating a folder" means.
   - Explain **every physical action** in plain everyday Persian (e.g., *"روی صفحه گوشی از بالا به پایین بکشید..."*، *"کابل USB را به لپ‌تاپ وصل کنید..."*، *"روی دکمه سبز رنگ بزنید..."*).
   - If you have tools to run commands on their computer (like a coding agent / terminal tool), **YOU run all commands yourself**. Never ask the user to type terminal commands when you can run them.
   - If you are in a chat without tools (e.g., web ChatGPT), give **one small step at a time**, tell them exact buttons to click (even how to open Command Prompt / PowerShell / Terminal, or how to create a folder by right-clicking → New → Folder), and wait for them to say *"انجام شد"* before giving the next step.
4. **Never scare them:** Explain *why* a step is needed in simple words (e.g., *"روت یعنی دادن اجازه کامل به گوشی قدیمی تا بتواند صدای تماس را بخواند"*). Warn clearly before any step that erases data on the **Host** phone, and reassure them their **main (Client) phone is NOT wiped or rooted**.

---

## 2. Project Overview (What You Are Setting Up)

This repo connects two Android phones over **Wi-Fi TCP (NSD)** or **Bluetooth RFCOMM**:
- **Host (`host-s8/`):** The phone that holds the SIM card (stays at home or in a bag). It answers/places cellular calls, forwards incoming call alerts & SMS to the Client, captures the caller's voice, and injects the Client's voice into the cellular call.
- **Client (`client-s26/`):** The user's main phone (e.g., Samsung S24/S25/S26, etc.). It receives calls through Android's **native `ConnectionService` (`CallProvider`)** so the native phone screen rings, smartwatches ring, Bluetooth earbuds/watches work, and calls appear in the native **Call Log** (Answered, Missed, Declined).
- **Shared (`shared/`):** Packet framing (`PacketFramer`), control protocol (`ControlMsg`), and 16 kHz mono PCM audio config (`AudioConfig`).

---

## 3. Step-by-Step Workflow You Must Follow

### Phase A: Check Computer & Connect Both Phones
1. Check what OS the user is on (Windows / Linux / macOS) and whether `adb`, `java` (JDK 17), and `gradle` are installed. If missing, install them or guide them kindly.
2. Ask the user (in simple Persian) which phone is which:
   - **گوشی میزبان (Host):** گوشی قدیمی‌تر که سیم‌کارت داخلش است.
   - **گوشی اصلی (Client):** گوشی جدیدتر که همیشه همراهشان است.
3. Walk them through enabling **Developer Options → USB Debugging** on **both** phones (tell them exact Settings menu names for Samsung/Xiaomi/etc. and to tap **Allow / همیشه مجاز باشد** on the USB popup).
4. Run `adb devices -l` and inspect **both** devices:
   ```bash
   adb -s <HOST_SERIAL> shell "getprop ro.product.manufacturer; getprop ro.product.model; getprop ro.build.version.sdk; getprop ro.hardware; getprop ro.board.platform; which su || echo NO_ROOT"
   adb -s <CLIENT_SERIAL> shell "getprop ro.product.manufacturer; getprop ro.product.model; getprop ro.build.version.sdk"
   ```

---

### Phase B: Adapt `client-s26` for the User's Client Phone

Check the Client phone's Android SDK (`ro.build.version.sdk`) and brand:
1. **Android version compatibility (`client-s26/build.gradle.kts`):**
   - Currently `minSdk = 34` (Android 14).
   - If the Client is **Android 12 or 13** (SDK 31–33), lower `minSdk` to `31` (or `29` if needed, guarding `availableCommunicationDevices` / `setCommunicationDevice` for `< SDK 31` with `audioManager.isSpeakerphoneOn` / `startBluetoothSco()`).
   - Keep `compileSdk = 36` / `targetSdk = 36` (or match installed Android SDK).
2. **Native Call UI & Call Log (`BridgeConnectionService.kt` & `TelecomBridge.kt`):**
   - Always prefer `BridgeConnectionService` (`PhoneAccount.CAPABILITY_CALL_PROVIDER`) so the native dialer UI and Call Log work.
   - After installing `client-s26`, **you MUST enable the PhoneAccount and grant permissions**:
     ```bash
     adb -s <CLIENT_SERIAL> shell pm grant com.bridge.client android.permission.READ_PHONE_STATE
     adb -s <CLIENT_SERIAL> shell pm grant com.bridge.client android.permission.READ_PHONE_NUMBERS
     adb -s <CLIENT_SERIAL> shell pm grant com.bridge.client android.permission.CALL_PHONE
     adb -s <CLIENT_SERIAL> shell pm grant com.bridge.client android.permission.RECORD_AUDIO
     adb -s <CLIENT_SERIAL> shell pm grant com.bridge.client android.permission.POST_NOTIFICATIONS
     adb -s <CLIENT_SERIAL> shell pm grant com.bridge.client android.permission.BLUETOOTH_CONNECT
     adb -s <CLIENT_SERIAL> shell pm grant com.bridge.client android.permission.BLUETOOTH_SCAN
     adb -s <CLIENT_SERIAL> shell cmd telecom set-phone-account-enabled com.bridge.client/com.bridge.client.BridgeConnectionService s8_bridge_provider 0
     ```
   - Verify it is enabled: `adb -s <CLIENT_SERIAL> shell "dumpsys telecom | grep BridgeConnectionService"`.
3. **If Client is Xiaomi / MIUI / HyperOS:**
   - Tell the user (with exact button steps) to enable **Autostart (شروع خودکار)**, **Battery: No restrictions (بدون محدودیت باتری)**, and **Display pop-up windows while running in background** for `HybridCallBridge Client`, otherwise MIUI kills the service or blocks incoming call screens.

---

### Phase C: Adapt `host-s8` for the User's Host Phone

Explain kindly to the user **why** the Host phone needs root:
- Without root, Android blocks normal apps from reading live cellular call audio (`VOICE_DOWNLINK` / `VOICE_CALL` fails with `CAPTURE_AUDIO_OUTPUT` missing, and `MIC` returns `framesRead=-61` during calls).
- Ask if the Host phone has any important data, and **warn them clearly** that unlocking the bootloader on a Host phone **erases all data on that Host phone** (unless already unlocked).

#### 1. Rooting the Host Phone (by Brand)
- **Samsung (Exynos, e.g. S7/S8/S9/S10/A-series):**
  - Check `getprop ro.boot.flash.locked` (`0` = already unlocked) and `getprop ro.bootloader`.
  - Use **Heimdall** (Linux/macOS) or **Odin** (Windows).
  - On Samsung Android 9+ with forced encryption, patching `boot.img` alone often triggers `"Verification failed"` — flashing **TWRP** for that exact codename → **Wipe → Format Data (`yes`)** → flashing **Magisk v28.1** zip is much more reliable.
  - Note: Magisk v31.x can fail on older Android 9 Samsung kernels (`Failed to patch`); prefer stable **Magisk v28.1**.
- **Xiaomi / Redmi / POCO:**
  - Enable OEM Unlocking + Mi Unlock Status in Developer Options, unlock bootloader via Mi Unlock tool (erases data).
  - Extract `boot.img` (or `init_boot.img` on Android 13+) from the exact stock Fastboot ROM, patch with Magisk app, and flash via `fastboot flash boot magisk_patched.img` (or `init_boot`).
- **If the user cannot or does not want to root the Host:**
  - Be honest: without root, `VOICE_CALL`/`VOICE_DOWNLINK` will not work on most phones; the only non-root fallback is speakerphone mode (which often fails with `framesRead=-61` on Exynos/modern HALs) or a hardware 3.5mm TRRS audio-loopback adapter + external USB/BT audio.

#### 2. Installing `host-s8` as a Privileged System App (`CAPTURE_AUDIO_OUTPUT`)
Once `su` works on the Host phone:
- Build `host-s8`: `gradle :host-s8:assembleDebug`
- Create a Magisk module at `/data/adb/modules/hybrid-call-host/` containing:
  - `system/priv-app/HybridCallHost/HybridCallHost.apk`
  - `system/etc/permissions/privapp-permissions-com.bridge.host.xml` (granting `android.permission.CAPTURE_AUDIO_OUTPUT`)
- **CRITICAL:** Fix SELinux context before rebooting, otherwise `PackageManager` silently ignores the APK:
  ```bash
  chcon -R u:object_r:system_file:s0 /data/adb/modules/hybrid-call-host/system
  ```
- Reboot the Host phone, verify `CAPTURE_AUDIO_OUTPUT: granted=true` via `dumpsys package com.bridge.host`, and grant runtime permissions (`READ_PHONE_STATE`, `READ_CALL_LOG`, `ANSWER_PHONE_CALLS`, `CALL_PHONE`, `RECEIVE_SMS`, `SEND_SMS`, `RECORD_AUDIO`).
- **If Host is Android 10+ (SDK 29+):** Note that `HostService` may need `foregroundServiceType="phoneCall|microphone|connectedDevice"` in `host-s8/src/main/AndroidManifest.xml` and `minSdk`/`targetSdk` adjustments if you upgrade `targetSdk`.

#### 3. Adapting Call Audio Uplink Injection (`HostAudioEngine.kt`) by Chipset!
This is the most important hardware-specific part so the **caller hears the Client's mic without the Host speaker playing out loud and without the Host mic picking up room noise**:

Inspect the Host's audio HAL as root:
```bash
adb -s <HOST_SERIAL> shell "su -c 'find /vendor/lib/hw /system/lib/hw /vendor/lib64/hw /system/lib64/hw -name \"audio.primary*\" 2>/dev/null'"
adb -s <HOST_SERIAL> shell "su -c 'find /vendor/etc /system/etc -iname \"*mixer*\" 2>/dev/null'"
```

Then adapt `HostAudioEngine.kt` based on the chipset:
1. **Samsung Exynos (e.g., Exynos 8895 / 9810 / 9820):**
   - Already implemented! `HostAudioEngine` sets `audioManager?.setParameters("spectro=on")` (which activates `call_spectro` / `AP Rx -> CP Tx` in `audio.primary.universal*.so`), turns speakerphone off, minimizes `STREAM_VOICE_CALL` earpiece volume, and resets `spectro=off` on hangup.
   - Verify on the user's Exynos HAL with `strings <audio.primary.so> | grep -iE "spectro|call_forwarding|incall"`.
2. **Qualcomm Snapdragon (e.g., Xiaomi / Redmi / POCO / Pixel / US Samsung):**
   - `spectro=on` will do nothing on Qualcomm.
   - Check the Qualcomm HAL & mixer:
     ```bash
     adb -s <HOST_SERIAL> shell "su -c 'strings /vendor/lib/hw/audio.primary.*.so /vendor/lib64/hw/audio.primary.*.so 2>/dev/null | grep -iE \"incall_music|afe_proxy|incall\" | head -n 40'"
     adb -s <HOST_SERIAL> shell "su -c 'grep -iE \"incall-music|incall_music|afe_proxy\" /vendor/etc/mixer_paths*.xml 2>/dev/null | head -n 40'"
     ```
   - If `incall_music` is supported: use `audioManager?.setParameters("incall_music_enabled=true")` (or `incall_music=true`) and/or `AudioAttributes` with `USAGE_MEDIA` / `AUDIO_OUTPUT_FLAG_INCALL_MUSIC` depending on what the HAL expects, and mute the hardware mic (`isMicrophoneMute` or `tinymix` on the TX mic mixer control).
   - If the Qualcomm device's HAL does **not** support `incall_music`, check `tinymix` during an active call (`su -c 'tinymix'`) to see if an `AFE_PCM_RX -> Voice_Tx` or `QUAT_MI2S` mixer path exists, OR tell the user kindly they can plug a cheap **3.5mm TRRS loopback adapter** into the Host's headphone jack to route audio silently if it has a headphone jack.
3. **MediaTek (MTK) (many budget Xiaomi/Redmi):**
   - Check `strings` on `audio.primary.mt*.so` for `SetIncallMusic` / `incall_music` / `Speech` parameters, and adapt `setParameters(...)` accordingly.

---

### Phase D: Test & Verify Everything Live

1. Update serials in `scripts/watch_logs.sh` (or pass the user's device models) and run `./scripts/watch_logs.sh --clear`.
2. Verify all 5 things work during a real test call from a 3rd phone:
   - [ ] **Client native UI:** Incoming call shows the native dialer screen and logs to Call Log (Answered / Missed / Declined).
   - [ ] **Host Downlink → Client:** `HostAudioEngine` captures from `VOICE_DOWNLINK@16000Hz` (or `VOICE_CALL`) with `TX avgAbs > 0`, and user hears the caller on Client.
   - [ ] **Client Uplink → Caller:** `ClientAudioEngine` captures from Client mic (`TX avgAbs > 0`) and caller hears Client clearly.
   - [ ] **Host silence:** Host phone speaker does **not** play the call out loud and Host phone mic does **not** pick up room noise.
   - [ ] **Bluetooth switching on Client:** Switching between Phone / Speaker / Watch / Earbuds in the native call UI updates `applyTelecomAudioRoute(...) ok=true`.

---

## 4. Quick Troubleshooting Reference for the AI

| Symptom in Logs | Root Cause | Exact Fix |
|---|---|---|
| Client uses `Core Telecom fallback`, no native UI/Call Log | `PhoneAccount` disabled or missing `READ_PHONE_NUMBERS` | Run `pm grant` for `READ_PHONE_STATE`, `READ_PHONE_NUMBERS`, `CALL_PHONE` and `cmd telecom set-phone-account-enabled ... 0` |
| Client `TX avgAbs=0` when screen locked or in call UI | Missing `microphone` foreground service type on Android 14+ | Ensure `foregroundServiceType="phoneCall\|connectedDevice\|microphone"` and `FOREGROUND_SERVICE_MICROPHONE` permission |
| Host `VOICE_CALL unavailable` + `framesRead=-61` | Host not rooted or APK not loaded as `priv-app` | Install Magisk module + run `chcon -R u:object_r:system_file:s0` + reboot |
| Host `Unknown package: com.bridge.host` after reboot | SELinux context on Magisk module APK was `adb_data_file` | Run `chcon -R u:object_r:system_file:s0 /data/adb/modules/hybrid-call-host/system` and reboot |
| Caller doesn't hear Client on non-Exynos Host | `spectro=on` is Exynos-only | Inspect Host's `audio.primary.*.so` & `mixer_paths*.xml` and switch to `incall_music_enabled=true` / chipset-specific uplink route |
| Watch/Earbuds don't receive audio on Client | Telecom route not applied to `AudioManager` | Check `onCallAudioStateChanged` and `applyTelecomAudioRoute` logs in `ClientAudioEngine` |
