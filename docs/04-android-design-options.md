# 04. Android 實作方案設計與對比

本文件比較在 Android 平台上實現「Rainbow-ONGEKI-2 原生支援 SaGEKI」的技術路線，並規劃共享核心架構與測試清單。

---

## 1. 四種技術路線對比

| 路線 | 實作方式 | 優點 | 缺點 / 風險 | 推薦度 |
| :--- | :--- | :--- | :--- | :--- |
| **方案 A**<br>NPatch Xposed 模組 + Mageki Loopback | 用 NPatch 注入模組 Hook `UnityPlayerActivity`，在遊戲同進程內用 `UsbManager` 讀寫 `0x0CA3:0x0021`，並透過 `127.0.0.1` TCP/UDP 轉發給遊戲內建的 `MagekiControllerService`。 | 1. **免 Hook `libil2cpp.so`**，遊戲更新不易失效<br>2. 完整支援絕對搖桿、10 鍵、LED、PN532 刷卡<br>3. 同進程執行，不會被 Android 殺後台斷線<br>4. 可在遊戲內疊加狀態／校準浮動視窗 | 需透過 NPatch 重打包簽名 APK；需實測重簽名是否影響 `SGAuthSecureStore` 登入憑證。 | ★★★★★（NPatch 首選） |
| **方案 B**<br>獨立 Android 橋接 App + Mageki Loopback | 寫一個獨立 Android App（Foreground Service），透過 `USB_DEVICE_ATTACHED` 取得 `0x0CA3:0x0021` 權限，開本機 `127.0.0.1` Socket 供原版 SaGEKI 的 Mageki 連線。 | 1. **完全不修改/不重簽 SaGEKI APK**<br>2. 零簽名校驗／帳號風險<br>3. 可插線自動啟動 | 需同時執行背景服務（需設定電池最佳化白名單以防系統休眠限流）。 | ★★★★★（免改包首選） |
| **方案 C**<br>NPatch 注入虛擬手把 `KeyEvent`/`MotionEvent` | 在 `UnityPlayerActivity` 層把 IO4 按鍵與搖桿轉成標準 Android Gamepad 事件餵給 `MU3.HidGamepadInput`。 | 不需理會 Mageki 協議。 | 無法回傳 LED 燈效與 Aime 刷卡；受限於 `HidGamepadInput` 的死區／靈敏度演算法，滑桿手感不佳。 | ★★☆☆☆ |
| **方案 D**<br>NPatch + Native `.so` Inline Hook `libil2cpp.so` | 使用 Dobby/ShadowHook 直接攔截 `AMDaemon.UsbIO` 或 `ApplyHidInput`。 | 理論上可控管最底層輸入結構。 | 每次 SaGEKI 更新都要重新定位 `libil2cpp.so` RVA 偏移，維護成本過高，無必要。 | ★☆☆☆☆ |

---

## 2. 建議架構：共享核心模組（`io4-mageki-core`）

由於**方案 A（NPatch 模組）**與**方案 B（獨立橋接 App）**的核心邏輯完全相同，建議未來建立 Android Gradle 專案時拆分為三個模組：

```text
android/
├── io4-mageki-core/       # 純 Android USB + Socket 核心（無 UI / 無 Xposed 依賴）
│   ├── UsbIo4Transport    # UsbManager 列舉 0x0CA3:0x0021、過濾 Boot Keyboard 介面、讀寫 63B HID Report
│   ├── RainbowIo4Codec    # 移植本專案 tools/rainbow_io4.py 的解析與 LED 編碼邏輯
│   ├── MagekiBridge       # 127.0.0.1 TCP/UDP 客戶端/伺服端，雙向轉發按鍵、搖桿、LED、Aime
│   └── BridgeEngine       # 高優先序讀取執行緒與斷線重連狀態機
├── app-bridge/            # 方案 B：獨立前景服務 App（含 USB_DEVICE_ATTACHED Intent Filter）
└── xposed-npatch-module/  # 方案 A：NPatch / LSPosed 模組，Hook UnityPlayerActivity 生命週期啟動 BridgeEngine
```

---

## 3. 目前開發環境盤點

目前已偵測到的本地工具：
- `python` / `python3`（已安裝，可用於協議原型驗證與單元測試）
- `node`（已安裝）
- `git`（已安裝）
- `adb`（已安裝於 platform-tools）

尚未安裝（後續進入編譯 Android APK / Xposed 模組階段時需要準備）：
- JDK 17+
- Android SDK（Build-Tools / Platform API）與 Gradle

---

## 4. 實機測試檢查清單（Hardware & OS Checklist）

1. **Android USB 複合裝置介面選擇**：
   - 確認在實機插入 Rainbow-ONGEKI-2（IO4 模式）後，`UsbDevice.getInterfaceCount()` 回傳的各個 `UsbInterface` descriptor（`interfaceClass`、`interfaceSubclass`、`interfaceProtocol`、`endpointCount`），驗證能精確跳過鍵盤介面並對 IO4 介面呼叫 `claimInterface(..., force = true)`。
2. **OTG 供電能力（70 顆 RGB LED）**：
   - 手台包含 `ESP32S2F` + `PN532` + 70 顆 RGB LED，全亮功耗可能超出部分手機 OTG 上限造成斷線重啟。測試時應先關閉/調暗燈條驗證通訊，或搭配支援 PD 外接供電的 Type-C Hub。
3. **NPatch 重打包測試（方案 A 前置檢查）**：
   - 用 NPatch（先不掛任何模組）修補 SaGEKI 後安裝，確認：
     - 可正常進入遊戲並讀取外部 `OngekiData`；
     - `SGAuthSecureStore` 與存檔功能正常；
     - 在同進程內不與 `KdxCardBridge` 的 USB 權限廣播衝突。
4. **Input 延遲與執行緒優先序**：
   - USB Interrupt IN 輪詢執行緒需設定 `Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)` 並避免在迴圈內產生多餘 GC 物件，確保 1ms~2ms 等級的低抖動回報。
