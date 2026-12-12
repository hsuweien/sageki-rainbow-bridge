# 05. KanadeDX-Oniimai 參考架構筆記

本文件記錄從開源專案 [`kyarameru0/KanadeDX-Oniimai`](https://github.com/kyarameru0/KanadeDX-Oniimai)（LSPosed API 102 模組，用於在 Android 上連接 Oniimai 手台與 KanadeDX）汲取的工程設計經驗，以及本專案如何取捨。

---

## 1. 值得直接採用的設計（Android USB + LSPosed API 102）

### 1.1 `UsbIo.java` — 高可靠度 Android USB HID 傳輸模式
- **單一讀取執行緒獨占 `UsbDeviceConnection.requestWait()`**：
  - 在 Android `UsbDeviceConnection` 上，`requestWait()` 會返回同一個連線下**所有端點**（IN 與 OUT）的完成事件。
  - 若由不同執行緒各自呼叫 `requestWait()`，LED 輸出很容易搶走按鍵 Input Report 或造成狀態錯亂。
  - **解法**：只讓高優先序（`THREAD_PRIORITY_URGENT_AUDIO`）的 HID Input 讀取執行緒呼叫 `requestWait()`；當 `done === outputRequest` 時，透過 `CompletableFuture` 喚醒等待中的 LED 寫入呼叫端。
- **Interrupt OUT 與 HID `SET_REPORT` 雙路徑**：
  - 若該 HID 介面具有 Interrupt OUT 端點，優先走非同步 `UsbRequest`；若沒有 OUT 端點，自動改用標準 HID Control Transfer `SET_REPORT`：
    - `requestType = 0x21`（Host-to-Device | Class | Interface）
    - `request = 0x09`（`SET_REPORT`）
    - `value = 0x0200 | reportId`（Output Report = `0x02`）
    - `index = usbInterface.id`
- **輸出錯誤隔離（Output Error Isolation）**：
  - LED 寫入超時或失敗時只標記 `outputFailed = true` 停用本次連線的燈光輸出，**絕不中斷按鍵與搖桿讀取執行緒**。

### 1.2 `KanadeModule.java` — `UnityPlayerActivity` 生命週期與防誤觸
- 針對同時帶有鍵盤／搖桿複合介面的街機手台，Hook `Activity.dispatchKeyEvent` 與 `Activity.dispatchGenericMotionEvent`，比對 `event.device` 的 `vendorId` / `productId` 後直接攔截消費掉來自該手台複合鍵盤介面的系統事件，避免 Android/Unity 把它當成鍵盤或一般搖桿重複觸發。
- 將 USB 監聽與生命週期綁在 `onCreate` / `onResume` / `onPause` / `onDestroy` 上。

### 1.3 `META-INF/xposed/` — LSPosed API 102（NPatch Vector 核心）宣告
- `module.prop`：`minApiVersion=102`、`targetApiVersion=102`、`staticScope=true`、`exceptionMode=protective`
- `java_init.list`：註冊 `XposedModule` 實作類別
- `scope.list`：指定目標套件 `jp.anontokyo.SaGEKI`

---

## 2. 本專案刻意**不採用**的部分（因為 SaGEKI 更有優勢）

| `KanadeDX-Oniimai` 採用的複雜架構 | 本專案 (`SaGEKI`) 的簡化策略 |
| :--- | :--- |
| **`native_init` + C++ Inline Hook `libil2cpp.so`**（含 ELF Build-ID 檢查、`target_160.h`/`target_165.h` 硬編碼 RVA、16-byte FNV-1a 指紋驗證） | **完全不需要！** SaGEKI 已內建 `MU3.MagekiControllerService`（支援 `127.0.0.1` TCP/UDP）。純 Java/Kotlin 橋接就能跨遊戲版本運作，不會因更新失效。 |
| **`NativeLoader.java`**（為了應對 NPatch 內嵌模式缺少 `nativeLibraryDir`，將 `.so` 解壓到目標 App `code_cache` 並驗證 CRC/ELF） | 因無需夾帶 `.so`，純 Java/Kotlin 模組在 NPatch `--embed` 與 `--manager` 模式下都可直接運作。 |
| **外接螢幕 `SurfaceControl` / `Presentation` 旋轉與手機 NFC 轉送服務** | 超出本階段目標；未來若需擴充可再參考其 `DisplayOutput.java` 與 `PhoneNfcService.java`。 |
