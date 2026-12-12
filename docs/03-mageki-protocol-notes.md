# 03. SaGEKI 內建 Mageki 協議規格（已交叉驗證）

本文件彙整自 `SaGEKI_Android_arm64_b3a82632ba0c_20261028-100608.apk` 的 `global-metadata.dat`（`MU3.MagekiControllerService` 符號）與上游開源專案 `Sanheiii/Mageki`、`Sanheiii/ongeki-io`（`IO.cs` / `TcpIO.cs` / `UdpIO.cs`）的交叉比對結果。

---

## 1. 傳輸角色與網路限制

### 1.1 SaGEKI 端限制（來自 `global-metadata.dat`）
- **列舉 `MagekiTransportMode`**：`UDP`、`TCP`（另可於設定中關閉 `off`）。
- **Host 白名單驗證**：`"Mageki TCP host must be a loopback, private, or link-local IPv4 address."` —— 明確支援 `127.0.0.1` 本機回環以及區網私有 IPv4 位址。
- **Port 範圍**：`1..65535`（`Mageki` / `ongeki-io` 常見預設為 `4354`）。
- **容量常數**：`ButtonCount = 10`、`LedChannelCount = 18`。

### 1.2 TCP / UDP 連線角色方向
- **UDP 模式**：
  - **SaGEKI（遊戲）** 在設定的 `MagekiPort` 上監聽（`UdpClient(port)`）。
  - **控制器 / 橋接器** 主動每 ~400ms 發送 `Hello` 心跳封包 `[0xFF, token]` 至 `<MagekiHost>:<MagekiPort>`；收到遊戲回傳相同的 `Hello` Echo 後進入連線狀態，立即送出 `RequestValues`（`[0x06]`）並開始雙向收發（逾時 ~1500ms 視同斷線）。
- **TCP 模式**：
  - **控制器 / 橋接器** 作為 **TCP Server** 監聽 `127.0.0.1:<port>`（或區網位址，啟用 `TCP_NODELAY`）。
  - **SaGEKI（遊戲）** 作為 **TCP Client** 主動連線至 `<MagekiHost>:<MagekiPort>`。
  - 連線建立後，橋接器每 ~400ms 發送 `Hello` `[0xFF, token]`；遊戲收到後原樣回傳 `Hello` Echo，橋接器收到第一個 Echo 即送出 `RequestValues`（`[0x06]`）並開始串流輸入、接收 `SetLed` / `SetLever`。

---

## 2. Wire Framing 與訊息定義（無長度前綴，依 Opcode 決定固定長度）

所有多字節整數皆為 **Little-Endian**。無額外封包長度標頭，每個封包以第 1 byte 的 `MessageType` 區分：

### 2.1 控制器 / 橋接器 → 遊戲（Upstream）

| `MessageType` | 值 | 總長度 | Payload 格式 | 說明 |
| :--- | :--- | :--- | :--- | :--- |
| `ButtonStatus` | `1` (`0x01`) | `3 bytes` | `[1, index(0..9), value]` | `value`: `0` = 放開，`1+` = 按下 |
| `MoveLever` | `2` (`0x02`) | `3 bytes` | `[2, lo, hi]` | `int16` Little-Endian（`-32768..32767`），與 `mu3_io_get_lever` 一致 |
| `Scan` | `3` (`0x03`) | `2 / 12 / 20 bytes` | `[3, 0]`（無卡，2B）<br>`[3, 1, b0..b9]`（10B BCD Aime，12B）<br>`[3, 2, 18B]`（FeliCa IDm+PMm+SysCode，20B） | 對應 SaGEKI `TryDecodeBcdAccessCode` |
| `Test` | `4` (`0x04`) | `2 bytes` | `[4, 0/1]` | TEST 機台開關 |
| `Service` | `5` (`0x05`) | `2 bytes` | `[5, 0/1]` | SERVICE 機台開關 |
| `RequestValues` | `6` (`0x06`) | `1 byte` | `[6]` | 請求遊戲立即同步當前 LED 與 Lever 狀態 |
| `Hello` | `255` (`0xFF`) | `2 bytes` | `[0xFF, token]` | 心跳與連線探測 |

#### 10 顆按鍵索引順序（`ButtonStatus` `index = 0..9`）
與 `Sanheiii/Mageki` `OutputData.GameButtons` 一致：
- `0`: `L1` (`LEFT_A`)
- `1`: `L2` (`LEFT_B`)
- `2`: `L3` (`LEFT_C`)
- `3`: `LS` (`LEFT_SIDE`)
- `4`: `LM` (`LEFT_MENU`)
- `5`: `R1` (`RIGHT_A`)
- `6`: `R2` (`RIGHT_B`)
- `7`: `R3` (`RIGHT_C`)
- `8`: `RS` (`RIGHT_SIDE`)
- `9`: `RM` (`RIGHT_MENU`)

### 2.2 遊戲 → 控制器 / 橋接器（Downstream）

| `MessageType` | 值 | 總長度 | Payload 格式 | 說明 |
| :--- | :--- | :--- | :--- | :--- |
| `SetLed` | `20` (`0x14`) | `19 bytes` | `[20, ch0..ch17]` | 18 個 LED 通道（6 顆主按鍵 `L1..L3, R1..R3` × `R, G, B`；`0` = 滅，非 `0` = 亮），對應 SaGEKI `LedChannelCount = 18` |
| `SetLever` | `21` (`0x15`) | `3 bytes` | `[21, lo, hi]` | `int16` Little-Endian，遊戲回傳／重設搖桿數值 |
| `Hello` | `255` (`0xFF`) | `2 bytes` | `[0xFF, token]` | 回傳心跳 `token` 確認在線 |

---

## 3. 實機待確認項目（On-Device Verification TODO）

1. **Rainbow 實體 18 通道 LED 顏色對應順序**：
   - `SetLed` 傳來 18 bytes（6 鍵 × RGB），轉成 `rainbow-mu3io.dll` 的 18-bit `encode_led_report` 封包時，需於實機上觀察 `L1..L3 / R1..R3` 亮燈顏色是否與遊戲畫面一致（確認是否存在 R/G/B 順序或通道位移差異）。
2. **搖桿方向與靈敏度（Invert Lever）**：
   - 確認在 `SaGEKI` 遊戲中向左／向右推 Rainbow 霍爾搖桿時角色移動方向是否一致（橋接器與 PC 腳本皆已預留 `invert_lever` 選項）。
3. **PN532 Aime 刷卡延伸支援（選配）**：
   - 本專案目前優先打通按鍵、搖桿與 18 通道 LED；若後續要支援手台內建的 `PN532` 讀卡機，可再實作 USB CDC/HID 通訊並透過 `Scan` (`[3, 1, 10B BCD]`) 送入 SaGEKI。
