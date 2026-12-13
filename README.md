# SaGEKI × Rainbow / ONTROLLER 原生控制器專案

GitHub：https://github.com/hsuweien/sageki-rainbow-bridge  
Releases 下載：https://github.com/hsuweien/sageki-rainbow-bridge/releases  
安裝指南（PDF，10 頁）：[SaGEKI-Rainbow-Install-Guide-v0.8.3.pdf](docs/SaGEKI-Rainbow-Install-Guide-v0.8.3.pdf)  
NPatch 版使用說明書（PDF，7 頁）：[SaGEKI-Rainbow-NPatch-Manual-v0.8.3.pdf](docs/SaGEKI-Rainbow-NPatch-Manual-v0.8.3.pdf)

本專案讓 **Rainbow-ONGEKI-2（IO4 韌體模式）** 與 **DJDAO / Gamo2 ONTROLLER（WINUSB 模式）** 在 **Android** 平台上以原生街機手台方式遊玩 **SaGEKI (`jp.anontokyo.SaGEKI`)**。

核心架構採用 **SaGEKI 內建 `MU3.MagekiControllerService`（`127.0.0.1` TCP/UDP）＋ Android `UsbManager` HID 驅動**，提供兩種版本（目前同步為 **`v0.8.3`**）：
1. **獨立 Android 橋接 App**（`android/app-bridge` → `SaGEKI-Rainbow-Bridge-v0.8.3.apk`，**完全免改原版 SaGEKI APK**）
2. **NPatch / LSPosed API 102 模組**（`android/xposed-npatch-module` → `SaGEKI-Rainbow-NPatch-v0.8.3.apk`，注入 SaGEKI 進程自動橋接、遊戲內前景 NFC 讀卡，並內建 **Lunatic / Re:Master 白譜協作接力修補**）
3. **PC 測試模擬器與有線轉發橋**（`tools/mageki_bridge_pc.py`，可透過區網或 ADB 實測 SaGEKI）

---

## 專案目錄結構

```text
.
├── README.md
├── .github/workflows/build-android.yml    # GitHub Actions (正式 Tag 自動打包發佈 Release)
├── docs/
│   ├── 01-architecture-analysis.md        # SaGEKI APK 與 Rainbow 手台架構分析
│   ├── 02-rainbow-io4-protocol.md         # Rainbow IO4 USB HID 封包格式與 18ch LED 定義
│   ├── 03-mageki-protocol-notes.md        # 已驗證的 Mageki TCP/UDP Wire Protocol 規格
│   ├── 04-android-design-options.md       # 方案對比與共享核心設計
│   ├── 05-kanadedx-oniimai-reference.md   # 取材自 KanadeDX-Oniimai 的設計精華與取捨
│   ├── SaGEKI-Rainbow-Install-Guide-v0.8.3.pdf   # 安裝指南 PDF（雙版本安裝與 NPatch 打包步驟）
│   └── SaGEKI-Rainbow-NPatch-Manual-v0.8.3.pdf   # NPatch 版本完整使用說明書 PDF
├── tools/
│   ├── rainbow_io4.py                     # Rainbow IO4 HID 編解碼器
│   ├── win_hid.py                         # Windows 零依賴原生 Win32 HID 驅動 (ctypes)
│   ├── mageki_protocol.py                 # Mageki TCP/UDP Wire Protocol 編解碼器與 Diff 產生器
│   ├── mageki_bridge_pc.py                # PC 端模擬器 (--simulate)、實機橋接 (--hid) 與診斷 (--dump)
│   └── inspect_sources.py                 # APK / DLL 唯讀檢查工具
├── tests/
│   ├── test_rainbow_io4.py                # IO4 封包單元測試
│   └── test_mageki_protocol.py            # Mageki 編解碼與本機 TCP/UDP Loopback 整合測試
└── android/
    ├── io4-mageki-core/                   # 共享 Kotlin 核心 (USB IO4 / ONTROLLER + Mageki + NFC 解析)
    ├── app-bridge/                        # 獨立前景服務橋接 App (免改 APK)
    └── xposed-npatch-module/              # NPatch / LSPosed API 102 模組 + 白譜原生修補 Hook
```

---

## 1. 直接下載正式版 APK

前往本專案的 **GitHub Releases** 頁面下載已簽章的 `v0.8.3` APK：
- **獨立橋接版**：`SaGEKI-Rainbow-Bridge-v0.8.3.apk`（`app.SaGEKI.RainbowBridge`）
- **NPatch / LSPosed 模組版**：`SaGEKI-Rainbow-NPatch-v0.8.3.apk`（`io.sageki.rainbow.xposed`）

---

## 圖文說明書（PDF 線上預覽／下載）

| 說明書 | 適用對象／內容重點 | 線上預覽 | 直接下載 |
| :--- | :--- | :--- | :--- |
| **雙版本圖文安裝指南**（10 頁） | 新手入門、NPatch 管理器安裝與打包步驟、`Bridge` / `NPatch` 對比 | [docs/SaGEKI-Rainbow-Install-Guide-v0.8.3.pdf](docs/SaGEKI-Rainbow-Install-Guide-v0.8.3.pdf) | [下載 PDF](https://github.com/hsuweien/sageki-rainbow-bridge/raw/main/docs/SaGEKI-Rainbow-Install-Guide-v0.8.3.pdf) |
| **NPatch 版完整使用說明書**（7 頁） | `SaGEKI Rainbow NPatch` 全介面按鈕、狀態判讀、手台配置中心、前景 NFC 刷卡與 FAQ | [docs/SaGEKI-Rainbow-NPatch-Manual-v0.8.3.pdf](docs/SaGEKI-Rainbow-NPatch-Manual-v0.8.3.pdf) | [下載 PDF](https://github.com/hsuweien/sageki-rainbow-bridge/raw/main/docs/SaGEKI-Rainbow-NPatch-Manual-v0.8.3.pdf) |

---

## 2. 手機端使用方式

### 方式 A：獨立橋接 App（`app.SaGEKI.RainbowBridge`，免改遊戲 APK）
1. 安裝 `SaGEKI-Rainbow-Bridge-v0.8.3.apk`，透過 OTG 接上手台（建議使用帶 PD 供電的 Type-C Hub 避免燈效造成 OTG 掉電）。
2. 在主畫面「**手台類型 (IO)**」下拉選單選擇控制器：
   - **Rainbow (`0CA3:0021`)**：若尚未切換成 IO4 模式，可點「**Rainbow Manager 手台配置中心**」切換模式、校準搖桿或設定燈條／按鍵燈效。
   - **ONTROLLER (`0E8F:1216`)**：若尚未切換成 WINUSB 模式，可點「**ONTROLLER 設定中心**」切換模式，並調整全域亮度/模式、燈光測試、搖桿校準、死區與按鍵燈色／鍵位；預設 **`FN1` = `TEST`**、**`FN2` = `COIN / SERVICE`**。
3. 在橋接 App 內點下方 **請求 USB 權限 / 檢查手台連線**，即時狀態卡會顯示目前偵測到的手台與權限；手機／平板 NFC 讀卡預設關閉，首次開啟時會彈出提醒視窗引導至「開啟系統 NFC 設定 → 透過 NFC 啟動」管理（勾選「不再顯示此提示」後才不再彈出）。
4. 讀入或填入 20 位 Aime 卡號後開啟「**長按手台 COIN / FN2 鍵模擬刷卡（短按投幣）**」（短按為投幣/Service，長按 0.5 秒模擬刷卡），維持 IP `127.0.0.1` 與 Port `4354`，打開上方 **「啟動橋接服務」** 開關即可。
5. 打開原版 **SaGEKI → 設定 → Mageki**，設為 **TCP**、`127.0.0.1`、`4354` 即可遊玩。

### 方式 B：NPatch / LSPosed 模組（`io.sageki.rainbow.xposed`）
> 詳細圖文教學請見：[NPatch 版本完整使用說明書 (PDF)](docs/SaGEKI-Rainbow-NPatch-Manual-v0.8.3.pdf) ／ [圖文安裝指南 (PDF)](docs/SaGEKI-Rainbow-Install-Guide-v0.8.3.pdf)

1. 安裝 `SaGEKI-Rainbow-NPatch-v0.8.3.apk`（若使用 NPatch 內嵌模式，請使用此模組 Patch SaGEKI APK 後安裝；若使用 LSPosed / 管理器模式，將模組作用域勾選 `jp.anontokyo.SaGEKI` 即可）。
2. 桌面會出現 **SaGEKI Rainbow NPatch** 設定圖示（也可從 NPatch / LSPosed 模組設定點擊開啟）：
   - 可隨時開關 **「啟用內建橋接伺服器」**（若只想使用白譜修補、或想改用獨立橋接 App 時可關閉此開關）。
   - 可選擇手台類型（**Rainbow / ONTROLLER**）與開啟內建 **Rainbow Manager / ONTROLLER 設定中心**，並於狀態卡即時檢查手台連線。
   - 可開關 18 通道燈效、反轉搖桿、長按 COIN/FN2 模擬刷卡、**遊戲內手機／平板 NFC 讀卡**（支援 Aime / FeliCa，前景獨佔不彈窗）與 **Lunatic / Re:Master 協作接力修復**。
   - 在設定頁直接貼上 Aime 卡即可自動帶入 20 位卡號。
3. 設定完成後點 **「儲存並啟動 SaGEKI」**，在遊戲內將 Mageki 設為 **TCP**、`127.0.0.1`、`4354` 並允許 USB 權限即可遊玩（不需再另外開啟獨立背景橋接 App）。
4. 切回模組設定畫面可於「即時狀態」看到 **`白譜修補: ready hooks=5/5 ...`** 確認原生 Hook 運作狀態。

---

## 3. 自行編譯與本地測試

### 本地執行 PC 測試與單元測試
```powershell
python -m unittest discover -s tests -v
```
- `python -m tools.mageki_bridge_pc --mode tcp --host 0.0.0.0 --port 4354 --simulate`：PC 端模擬手台連線測試
- `python -m tools.mageki_bridge_pc --mode tcp --host 0.0.0.0 --port 4354 --hid`：Windows 使用內建純 Python `ctypes` Win32 HID 驅動（[tools/win_hid.py](tools/win_hid.py)）連接 Rainbow 實機

### 本地或雲端編譯 Android APK
- 使用 Android Studio 開啟 `android/` 目錄，即可同步並編譯 `:app-bridge` 與 `:xposed-npatch-module`。
- 本專案 [`.github/workflows/build-android.yml`](.github/workflows/build-android.yml) 僅在推送正式版本標籤（如 `v0.8.0`）或手動執行 `workflow_dispatch` 時觸發編譯與發佈 Release，並自動清理過往舊測試紀錄。
