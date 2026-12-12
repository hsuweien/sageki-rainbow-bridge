# 01. 架構分析：SaGEKI APK 與 Rainbow-ONGEKI-2

本文件整理自對 `SaGEKI_Android_arm64_b3a82632ba0c_20261028-100608.apk`、`RainbowManagerJS魔改版` 與 `rainbow-mu3io.dll` 的唯讀逆向檢查結果。

---

## 1. 遊戲端：SaGEKI (`jp.anontokyo.SaGEKI`)

### 1.1 執行環境與二進位架構
- **套件名稱**：`jp.anontokyo.SaGEKI`
- **引擎與 ABI**：Unity 6 IL2CPP (`arm64-v8a`)
  - 核心邏輯位於 `lib/arm64-v8a/libil2cpp.so`（約 94 MB）與 `assets/bin/Data/Managed/Metadata/global-metadata.dat`（IL2CPP Metadata v39，約 15.5 MB）。
  - 其餘原生函式庫包含 `libunity.so`、`libmain.so`、`libcri_ware_unity.so`、`libcri_mana_vpx.so`、`libsentry.so` 等。
- **Java 層結構（`classes.dex` / `classes2.dex`）**：Java 層極為精簡，主要負責啟動與系統橋接：
  - `com.unity3d.player.UnityPlayerActivity`
  - `jp.anontokyo.sageki.input.PhysicalKeyboardBridge`（處理實體鍵盤與 `KeyEvent`/`MotionEvent`）
  - `jp.anontokyo.sageki.KdxCardBridge`（已實作使用 Android `UsbManager` / `UsbDeviceConnection` 與 `jp.anontokyo.sageki.KDX_USB_PERMISSION` 存取 USB 讀卡機）
  - `jp.anontokyo.sageki.sgauth.SGAuthSecureStore`（本地安全憑證存儲）
  - `jp.anontokyo.sageki.SaGEKIExternalDataRootPickerActivity` / `SaGEKIFilePickerActivity`

### 1.2 Manifest 權限與 USB 能力
- `AndroidManifest.xml` **已宣告 `android.hardware.usb.host`**。
- 這代表該 App（以及透過 NPatch 注入同進程的 Xposed 模組）已具備透過 Android `UsbManager` 直接列舉並讀寫 USB 裝置的系統能力宣告，無須修改 Manifest。

### 1.3 內建輸入後端（從 `global-metadata.dat` 確認）
1. **觸控輸入**：螢幕虛擬按鈕與滑桿區域（可透過 `GameConfig.json` 與 `mu3.json` 調整）。
2. **實體鍵盤**：透過 `PhysicalKeyboardBridge` 對應 `IOBind` 鍵位設定。
3. **標準 Android 手把 (`MU3.HidGamepadInput`)**：透過 Unity InputSystem 接收標準 `AndroidGamepad` / `AndroidJoystick` 輸入，內含搖桿死區與靈敏度換算。
4. **網路控制器協議 (`MU3.MagekiControllerService`)**：
   - 支援 **TCP 與 UDP**（`MagekiTransportMode.UDP` / `TCP`）。
   - 明確允許 **`127.0.0.1`（Loopback）、私有網段與 Link-Local IPv4 位址**（從錯誤訊息 `"Mageki TCP host must be a loopback, private, or link-local IPv4 address."` 確認）。
   - 支援 **10 顆遊戲按鍵**、**類比搖桿**、**18 通道 LED 輸出** 與 **10-byte BCD Aime 卡號掃描**。
5. **關於 `HidSharp.dll`**：雖然 APK Metadata 中存在 `HidSharp` 相關符號，但在未 Root 的 Android 裝置上無法直接開啟 `/dev/hidraw*`，`HidSharp` 會退回 `UnsupportedHidManager`；因此 Android 端對非標準 HID 裝置的讀寫必須走 Java 層 `android.hardware.usb.UsbManager`。

---

## 2. 控制器端：Rainbow-ONGEKI-2（魔改版）

### 2.1 硬體規格（來自 `设备信息.pdf`）
- **主控晶片**：`ESP32S2F` + `STM32F130C8T6` + `FE2.1` USB Hub
- **搖桿感測器**：`AS5600` 霍爾磁性感測器（非線性電位器以外的高精度絕對角度讀數）
- **讀卡模組**：內建 `PN532` NFC（支援 Aime）
- **燈光**：70 顆 RGB LED（含三條側/中燈條與按鍵背光）

### 2.2 韌體模式差異（來自 `app.607b0d03.js` 與 `文件配置教学.pdf`）
- **Mode 0 — 鍵盤模式 (`device_mode = "0"`)**：僅供其他音遊使用，**不支援 ONGEKI 搖桿操控**。
- **Mode 1 — 抗日 / IO4 模式 (`device_mode = "1"`)**：
  - 由 Kishiro Yuiakira 透過修改官方韌體二進位檔，將一般搖桿模式的 HID 描述符魔改為 **SEGA 街機 IO4 (`837-15257`)** 的客製化 HID 描述符，USB VID 為 `0x0CA3`（3235），PID 為 `0x0021`（33）。
  - 在 IO4 模式下，L1~R3 按鍵燈光不再由內部設定控制，而是交由遊戲透過 HID Output Report 接管。
  - 因為 IO4 使用的是客製化 HID 報告格式，並非標準 USB Gamepad（Usage Page/Usage 不符一般手把定義），Android 系統 `InputManager` 與 Unity `HidGamepadInput` 無法直接將其辨識為標準手把。
  - 在 Windows PC 上需搭配 `rainbow-mu3io.dll`（透過 `hidapi` / `SetupAPI` 開啟特定 HID 介面）與 `mu3hook.dll` / `segatools.ini` 才能運作。
