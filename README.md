# SaGEKI × Rainbow-ONGEKI-2 原生控制器專案

**作者 / Author**：`hsuweien`

本專案致力於讓 **Rainbow-ONGEKI-2（魔改 IO4 韌體）** 在 **Android** 平台上以原生手台方式遊玩 **SaGEKI (`jp.anontokyo.SaGEKI`)**。

核心架構採用 **SaGEKI 內建 `MU3.MagekiControllerService`（`127.0.0.1` TCP/UDP）＋ Android `UsbManager` IO4 HID 驅動**，完全不需要 Hook `libil2cpp.so`，同時提供：
1. **獨立 Android 橋接 App**（`android/app-bridge`，**完全免改原版 SaGEKI APK**）
2. **純 Kotlin NPatch / LSPosed API 102 模組**（`android/xposed-npatch-module`，注入遊戲進程自動橋接並攔截複合鍵盤誤觸）
3. **PC 測試模擬器與有線轉發橋**（`tools/mageki_bridge_pc.py`，可立刻透過區網或 ADB 實測 SaGEKI）

> **唯讀原則（Read-Only Policy）**  
> 本專案所有程式與文件皆獨立建立於 `C:\Users\wayne\.gemini\antigravity\scratch\sageki-rainbow-io-research`。  
> 原始參考資料夾（`g:\我的雲端硬碟\wifi89 SHARE\SDDT\IO\RainbowManagerJS魔改版`）與原始 APK（`g:\我的雲端硬碟\wifi89 SHARE\SDDT\Sageki\安裝包\SaGEKI_Android_arm64_b3a82632ba0c_20261028-100608.apk`）**絕對不做任何修改**。

---

## 專案目錄結構

```text
sageki-rainbow-io-research/
├── README.md
├── .github/workflows/build-android.yml    # GitHub Actions 自動編譯雙 APK 與跑 JUnit 測試
├── docs/
│   ├── 01-architecture-analysis.md        # SaGEKI APK 與 Rainbow 手台架構分析
│   ├── 02-rainbow-io4-protocol.md         # Rainbow IO4 USB HID 封包格式與 18ch LED 定義
│   ├── 03-mageki-protocol-notes.md        # 已驗證的 Mageki TCP/UDP Wire Protocol 規格
│   ├── 04-android-design-options.md       # 方案對比與共享核心設計
│   └── 05-kanadedx-oniimai-reference.md   # 取材自 KanadeDX-Oniimai 的設計精華與取捨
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
    ├── io4-mageki-core/                   # 共享 Kotlin 核心 (USB IO4 + Mageki + Unit Tests)
    ├── app-bridge/                        # Phase 2：獨立前景服務橋接 App (免改 APK)
    └── xposed-npatch-module/              # Phase 3：純 Kotlin NPatch / LSPosed API 102 模組
```

---

## 1. 立即用 PC 測試 SaGEKI 連線（Phase 1）

### 跑單元測試與本機 TCP/UDP Loopback 整合測試
```powershell
python -m unittest discover -s tests -v
```

### 用 PC 模擬手台對手機上的 SaGEKI 測試（免裝額外套件）
1. 在手機的 **SaGEKI 設定 → Mageki**：
   - 模式選 **TCP**（或 UDP）
   - Host 填你電腦的區網 IP（或在 USB 除錯下執行 `adb reverse tcp:4354 tcp:4354` 後填 `127.0.0.1`）
   - Port 填 `4354`
2. 在電腦執行模擬器：
```powershell
python -m tools.mageki_bridge_pc --mode tcp --host 0.0.0.0 --port 4354 --simulate
```
連線成功後會看到模擬器開始左右掃動搖桿與脈衝按鍵，同時印出 SaGEKI 回傳的 `SetLed`（18 通道）封包。

### 用實體手台在 PC 端直接測試 SaGEKI（Windows 免裝任何額外套件／DLL）
Windows 版已內建純 Python `ctypes` Win32 HID 驅動（[win_hid.py](file:///C:/Users/wayne/.gemini/antigravity/scratch/sageki-rainbow-io-research/tools/win_hid.py)），**不需安裝 `hidapi.dll` 或額外 pip 套件**。把切換成 IO4 模式的 Rainbow-ONGEKI-2 插上電腦後即可執行：
```powershell
python -m tools.mageki_bridge_pc --mode tcp --host 0.0.0.0 --port 4354 --hid
```
若要將手台背面的 **`COIN` / `SERVICE` 鍵**或電腦鍵盤 **`Enter`** 映射成 Aime 刷卡（需填入 SaGEKI 卡片設定內的 20 位卡號）：
```powershell
python -m tools.mageki_bridge_pc --mode tcp --host 0.0.0.0 --port 4354 --hid --aime-code 01234567890123456789
```
若需單獨檢查手台原始按鍵與搖桿封包，可執行：
```powershell
python -m tools.mageki_bridge_pc --dump
```

---

## 2. 編譯 Android APK（Phase 2 & Phase 3）

目前這台電腦尚未安裝 JDK 17 與 Android SDK，因此有兩種最快的編譯方式：

1. **用 Android Studio 開啟 `android/`**：
   - 開啟 `C:\Users\wayne\.gemini\antigravity\scratch\sageki-rainbow-io-research\android`，等待 Gradle 同步完成後即可 Build：
     - `:app-bridge`（獨立橋接 App，推薦先測這個，**免改原版 SaGEKI APK**）
     - `:xposed-npatch-module`（給 NPatch `--embed` / `--manager` 或 LSPosed 使用）
2. **推送至 GitHub 使用雲端編譯**：
   - 本專案已附帶 [build-android.yml](file:///C:/Users/wayne/.gemini/antigravity/scratch/sageki-rainbow-io-research/.github/workflows/build-android.yml)，推上 GitHub 後會自動執行 `:io4-mageki-core:testDebugUnitTest` 並產出 `app-bridge-debug.apk` 與 `xposed-npatch-module-debug.apk` 供下載。

---

## 3. 手機端使用方式

### 方式 A：獨立橋接 App（`app-bridge`，推薦優先測試）
1. 安裝 `app-bridge-debug.apk` 並接上 OTG + Rainbow-ONGEKI-2（請先用 RainbowManagerJS 確認手台處於 **IO4 模式**，且建議使用帶 PD 供電的 Type-C Hub 避免 70 顆燈珠造成 OTG 掉電）。
2. 在橋接 App 內點 **請求 USB 權限 / 掃描手台** → 點「**本機 127.0.0.1**」→ **啟動橋接服務**（確認畫面上 `USB 裝置: 已連線`）。
3. 打開原版 **SaGEKI → 設定 → Mageki**，選 **TCP**、`127.0.0.1`、`4354`，即可直接遊玩。
4. **給 iPad / iPhone 透過熱點遊玩（`v0.2.0` 起）**：
   - Android 開啟 **5 GHz 個人熱點**、在橋接 App 勾選「**保持螢幕常亮**」並點「**熱點 / 區網 0.0.0.0**」（若遇無線抖動可關閉燈效回傳）。
   - 讓 iPad / iPhone 連上該熱點，並在 iOS 版 SaGEKI 的 Mageki **TCP** 填入畫面上顯示的 **本機 / 熱點 IP** 與 Port `4354`。（註：已透過反組譯確認 `SaGEKI 20261028-100608` 的 `RunUdp` 存在固定傳入 `null` 目標位址的 Bug，請使用 **TCP** 模式。）

### 方式 B：NPatch 模組（`xposed-npatch-module`）
1. 以 NPatch 搭配 `xposed-npatch-module-debug.apk` 修補 SaGEKI（或先做空包測試確認 `SGAuth` 與 `OngekiData` 正常）。
2. 在 SaGEKI 設定將 Mageki 設為 **TCP**、`127.0.0.1`、`4354`。
3. 進入遊戲時模組會自動接管 USB、啟動本機橋接並屏蔽手台複合鍵盤介面產生的系統按鍵干擾。
