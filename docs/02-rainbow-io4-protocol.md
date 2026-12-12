# 02. Rainbow IO4 USB HID 協議規格（已驗證）

本文件內容直接逆向驗證自：
- `Rainbow-mu3io/rainbow-mu3io.dll`（x64 PE 二進位機器碼分析）
- `RainbowManagerJS魔改版/js/app.607b0d03.js`（WebHID 上位機實作）

---

## 1. USB 裝置識別與介面篩選

- **Vendor ID (VID)**：`0x0CA3`（十進位 `3235`，SEGA）
- **Product ID (PID)**：`0x0021`（十進位 `33`）
- **複合裝置處理**：
  - 裝置同時暴露多個 HID 介面。在 Windows `rainbow-mu3io.dll` 中，列舉時會檢查裝置路徑是否結尾為 `"\kbd"`（ASCII `5c 6b 62 64`），若是鍵盤介面則跳過，並開啟非 `\kbd` 的 IO4 HID 介面。
  - 在 Android `UsbManager` 中對應的篩選邏輯為：選取 `USB_CLASS_HID (3)` 且非 Boot Keyboard（`bInterfaceProtocol != 1` / 非純鍵盤介面）的 `UsbInterface`，並透過其 `Interrupt IN / Interrupt OUT` Endpoint（或 Control Transfer `SET_REPORT` / `GET_REPORT`）進行通訊。

---

## 2. WebHID 上位機設定封包（Feature Report ID `2`）

來自 `app.607b0d03.js`（`receiveFeatureReport(2)` / `sendFeatureReport(2, buf)`，Payload 長度 `63` bytes）：

| Byte 偏移 | 欄位 | 說明 |
| :--- | :--- | :--- |
| `0` | `device_mode` | `0` = 鍵盤模式，`1` = IO4 模式 |
| `1..2` | 即時編碼器讀數（讀取時） | 校準流程中 `receiveFeatureReport(2)` 從回傳資料讀取編碼器值 `256 * b[1] + b[2]` |
| `3..4` | `left_value[0..1]` | 搖桿最左側校準值 |
| `5..6` | `right_value[0..1]` | 搖桿最右側校準值 |
| `7..10` | `rgb_mode` | `7`: 左燈條, `8`: 右燈條, `9`: 中央燈條, `10`: 按鍵燈模式 |
| `11..43` | `color` (RGB × 11 組) | 依序為左燈條、右燈條、中央燈條、左側鍵、右側鍵、`L1~L3`、`R1~R3` 的 R/G/B |

*(註：WebHID `receiveFeatureReport(2)` 回傳的 `DataView` 在 index `0` 為 Report ID `2`，因此 JS 內使用 `Ce(e) => ge.value[e + 1]` 存取。)*

---

## 3. HID Input Report（輸入回報，63 bytes）

`rainbow-mu3io.dll` 在 `mu3_io_poll()` 中準備一個 64-byte buffer（`buf[0] = 0x01`，傳給 `hid_read_timeout(..., 63)` / `ReadFile` 實際讀取長度為 63 bytes，其中 `buf[0]` 為 Report ID `0x01`）：

### 3.1 類比搖桿（Lever）
- **位置**：`buf[1]`（低位元組）、`buf[2]`（高位元組），Little-Endian 無號 16 位元整數：
  ```text
  raw_lever = buf[1] | (buf[2] << 8)   // uint16
  ```
- **換算為 Segatools 有號 16 位元格式（`mu3_io_get_lever`）**：
  ```text
  lever = int16(0x8000 - raw_lever)
  ```
  （在機器碼 `RVA 0x2bd0` 實作為 `mov eax, 0xffff8000; sub ax, [0x6844]; mov [rcx], ax`。）
  - 當 `raw_lever == 0x8000`（中點）時，`lever == 0`。
  - 當 `raw_lever == 0x4000` 時，`lever == +16384`。
  - 當 `raw_lever == 0xC000` 時，`lever == -16384`。
  - 當 `raw_lever == 0x0000` 時，`lever == -32768`。
  - 當 `raw_lever == 0xFFFF` 時，`lever == -32767`。

### 3.2 按鍵位元對應表（Buttons）

> **極性警告**：僅 `LEFT_SIDE` 與 `RIGHT_SIDE` 這 **2 顆**按鍵為 **Active-Low（低電位有效：`0` = 按下，`1` = 放開）**，其餘包含 `TEST` / `SERVICE` 在內皆為 **Active-High（高電位有效：`1` = 按下，`0` = 放開）**！

#### A. 操作按鍵（`opbtns`，對應 `mu3_io_get_opbtns`）

| 按鍵 | Segatools Bitmask | Report Byte | Bitmask | 有效極性 | 備註 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `TEST` | `0x01` | `buf[30]` | `0x02` | Active-High (`!= 0`) | 機器碼 `RVA 0x2775` (`test dil, 0x02; jne 0x2799` 設定 `0x01`) |
| `SERVICE` | `0x02` | `buf[29]` | `0x40` | Active-High (`!= 0`) | 機器碼 `RVA 0x27a4` (`test bl, 0x40; jne 0x27c8` 設定 `0x02`) |
| `COIN` | `0x04` | `buf[32]` | `0x02` | Active-High (`!= 0`) | 機器碼 `RVA 0x27d3` |

*(註：在標準 `segatools` `mu3io` 實作中，`TEST` / `SERVICE` 按下時若同時有實體按鍵事件會另觸發 F1/F2，但硬體狀態位元明確如上表。)*

#### B. 左側遊戲按鍵（`left`，對應 `mu3_io_get_gamebtns` 第一參數）

| 按鍵 | Segatools Bitmask | Report Byte | Bitmask | 有效極性 | 機器碼位置 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `LEFT_A` (`L1`) | `0x01` | `buf[29]` | `0x01` | Active-High (`!= 0`) | `RVA 0x280c` |
| `LEFT_B` (`L2`) | `0x02` | `buf[29]` | `0x20` | Active-High (`!= 0`) | `RVA 0x27e0` |
| `LEFT_C` (`L3`) | `0x04` | `buf[29]` | `0x10` | Active-High (`!= 0`) | `RVA 0x27ee` |
| `LEFT_SIDE` | `0x08` | `buf[32]` | `0x80` | **Active-Low (`== 0`)** | `RVA 0x2834` (`test dl, dl; jns`) |
| `LEFT_MENU` | `0x10` | `buf[32]` | `0x40` | Active-High (`!= 0`) | `RVA 0x284e` |

#### C. 右側遊戲按鍵（`right`，對應 `mu3_io_get_gamebtns` 第二參數）

| 按鍵 | Segatools Bitmask | Report Byte | Bitmask | 有效極性 | 機器碼位置 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `RIGHT_A` (`R1`) | `0x01` | `buf[29]` | `0x02` | Active-High (`!= 0`) | `RVA 0x27fc` |
| `RIGHT_B` (`R2`) | `0x02` | `buf[31]` | `0x01` | Active-High (`!= 0`) | `RVA 0x281a` |
| `RIGHT_C` (`R3`) | `0x04` | `buf[30]` | `0x80` | Active-High (`!= 0`) | `RVA 0x2827` (`test dil, dil; jns` 反向跳過，即負號=bit7 為 1 時設 bit2) |
| `RIGHT_SIDE` | `0x08` | `buf[30]` | `0x40` | **Active-Low (`== 0`)** | `RVA 0x2840` (`test dil, 0x40; jne` 跳過，即 bit6 為 0 時設 bit3) |
| `RIGHT_MENU` | `0x10` | `buf[30]` | `0x20` | Active-High (`!= 0`) | `RVA 0x285f` |

---

## 4. HID Output Report — 遊戲 LED 控制（63 bytes）

`mu3_io_led_set_colors(board, rgb)` 僅在 `board == 1` 時發送 HID Output Report（`RVA 0x2be0` 檢查 `cmp cl, 1; jne ret`）。

- **封包結構（共 63 bytes）**：
  - `buf[0] = 0x10`（HID Report ID `0x10`）
  - `buf[1] = 0x04`（IO4 `CMD_SET_GENERAL_OUT`）
  - `buf[2..4]`：18 個通道的開關位元（每個輸入 `rgb[i] != 0` 代表點亮，對應置 1）
  - `buf[5..62]`：`0x00`

- **18 通道 Bit 映射表（來自 `RVA 0x2950..0x2ae0`）**：

| 通道索引 `i` (`rgb[i]`) | 輸出 Byte | Bit 位置 (`1 << bit`) |
| :--- | :--- | :--- |
| `0` | `buf[2]` | `bit 7` (`0x80`) |
| `1` | `buf[2]` | `bit 4` (`0x10`) |
| `2` | `buf[2]` | `bit 6` (`0x40`) |
| `3` | `buf[2]` | `bit 3` (`0x08`) |
| `4` | `buf[2]` | `bit 5` (`0x20`) |
| `5` | `buf[2]` | `bit 2` (`0x04`) |
| `6` | `buf[2]` | `bit 1` (`0x02`) |
| `7` | `buf[2]` | `bit 0` (`0x01`) |
| `8` | `buf[3]` | `bit 7` (`0x80`) |
| `9` | `buf[3]` | `bit 6` (`0x40`) |
| `10` | `buf[3]` | `bit 5` (`0x20`) |
| `11` | `buf[3]` | `bit 4` (`0x10`) |
| `12` | `buf[3]` | `bit 3` (`0x08`) |
| `13` | `buf[3]` | `bit 2` (`0x04`) |
| `14` | `buf[3]` | `bit 1` (`0x02`) |
| `15` | `buf[3]` | `bit 0` (`0x01`) |
| `16` | `buf[4]` | `bit 7` (`0x80`) |
| `17` | `buf[4]` | `bit 6` (`0x40`) |

> 注意：`buf[2]` 對於 `rgb[0..5]` 的位元順序並不是遞減排列（`7, 4, 6, 3, 5, 2, 1, 0`），這對應 IO4 General Output 實體排線與 Rainbow 韌體的接腳定義，必須原封不動保留。
