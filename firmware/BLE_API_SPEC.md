# ADI Desk Pet + Keyring: BLE API, OTA and integration spec

Firmware: `AdiDeskPet/AdiDeskPet.ino` v1.0.0, protocol version 1.
All multi-byte integers are **little endian**. All text is ASCII, UTF-8 is not supported on the OLED.

## 1. Hardware, pins, build settings

| Function | GPIO | Notes |
|---|---|---|
| OLED SDA / SCL | 21 / 22 | SSD1306 0x3C, 400 kHz, bus recovery built in |
| Touch Head / Left / Right | 32 / 33 / 25 | TTP223, active HIGH, internal pull-down |
| Button 1 (Mode/Back) / Button 2 (Sleep/Wake) | 26 / 27 | active LOW, internal pull-up |
| Battery sense (added, optional) | 35 | 100k/100k divider from BAT+ (TP4056 OUT+). Set `BATT_SENSE_ENABLED 0` if not fitted |
| Reserved I2S, keep free | 18 BCLK, 19 WS, 23 DOUT (MAX98357A), 34 DIN (INMP441) | not used by this firmware. Cap speaker volume at 50-60 % in future audio code |

Arduino IDE: board "ESP32 Dev Module", partition scheme **"Minimal SPIFFS (1.9MB APP with OTA/190KB SPIFFS)"**, libraries "Adafruit GFX" and "Adafruit SSD1306". Works with arduino-esp32 2.0.x and 3.x (version-guarded).
Optional custom table, `partitions.csv` next to the sketch (4 MB flash):

```
# Name,   Type, SubType, Offset,   Size
nvs,      data, nvs,     0x9000,   0x5000,
otadata,  data, ota,     0xe000,   0x2000,
app0,     app,  ota_0,   0x10000,  0x1E0000,
app1,     app,  ota_1,   0x1F0000, 0x1E0000,
spiffs,   data, spiffs,  0x3D0000, 0x30000,
```

## 2. Security model (two layers)

1. **BLE pairing**: LE Secure Connections, passkey (`BLE_PASSKEY`, default `123456`) typed on the phone, bonding on. Every characteristic needs an encrypted, MITM-protected link.
2. **App handshake**: after connecting, send `AUTH:<APP_SECRET>` (default `adi-pet-2026`) on CMD. Until it succeeds only `HELLO` and `AUTH` work, and stream, OTA and notification writes are ignored. 3 wrong tries disconnects and locks AUTH for 30 s.

**Change both defaults before shipping.** The same `APP_SECRET` is the HTTP Basic-Auth password (user `adi`) of the Wi-Fi OTA page.

## 3. GATT table

Device name `ADI-PET-XXXX` (last 2 MAC bytes). Advertises the service UUID. Request **MTU 247**.

| Name | UUID | Properties | Use |
|---|---|---|---|
| Service | `a1d1c0de-0001-4e7b-9a30-5d3b0c9e1a00` | | |
| CMD | `a1d1c0de-0002-4e7b-9a30-5d3b0c9e1a00` | Write, Notify | text commands in, `OK:`/`ERR:`/`EVT:` replies out |
| STATUS | `a1d1c0de-0003-4e7b-9a30-5d3b0c9e1a00` | Read, Notify | live JSON, notified every 5 s and on change |
| STORAGE | `a1d1c0de-0004-4e7b-9a30-5d3b0c9e1a00` | Read (long) | storage JSON, filled by `GET_STORAGE` |
| STREAM | `a1d1c0de-0005-4e7b-9a30-5d3b0c9e1a00` | Write No Response | 128x64 frames |
| OTA_CTRL | `a1d1c0de-0006-4e7b-9a30-5d3b0c9e1a00` | Write, Notify | OTA control and notifications (binary) |
| OTA_DATA | `a1d1c0de-0007-4e7b-9a30-5d3b0c9e1a00` | Write No Response | OTA firmware chunks (binary) |

## 4. Commands (CMD characteristic, UTF-8, max 128 bytes)

Replies arrive as CMD notifications: `OK:<NAME>[:info]` or `ERR:<CODE>:<NAME>`. Commands are case-insensitive.

| Command | Effect | Reply / notes |
|---|---|---|
| `HELLO` | identify | `OK:HELLO:ADI-DESKPET-FW:1.0.0:1:<authed 0/1>` (tag, fw, proto, authed). Works before AUTH |
| `AUTH:<secret>` | unlock session | `OK:AUTH`, `ERR:DENIED:AUTH`, `ERR:LOCKED:AUTH` |
| `MOOD:<state>` | sticky mood | `NEUTRAL HAPPY SHY ANGRY SAD LOVE SURPRISED SLEEP`. Touch reactions still override for 2.5 s |
| `MODE:<PET\|KEY\|MENU>` | switch mode | PET/KEY are remembered across reboots. `ERR:BUSY_STREAM` / `ERR:BUSY_OTA` while busy |
| `TEXT:<badge>` | badge name | 1-12 printable ASCII, `"` and `\` become `?`. Saved to NVS |
| `SLEEP:<0\|1>` | `1` screen off (battery saver), `0` wake | same as Button 2 |
| `TIME:<unix>[:<tzMinutes>]` | set clock for the KEY clock card | e.g. `TIME:1796000000:330` for IST. Not persisted |
| `GET_STATUS` | force a STATUS notify | |
| `WIFI:ON:<SSID>:<PASS>` | start Wi-Fi (STA) | SSID must not contain `:`, PASS may. Empty PASS = open network. Reply `OK:WIFI_ON:CONNECTING`, later `EVT:WIFI_ON:<ip>` or `EVT:WIFI_OFF:FAIL` |
| `WIFI:OFF` | stop Wi-Fi, wipe session credentials | `OK:WIFI_OFF` |
| `GET_STORAGE` | build storage JSON | `OK:GET_STORAGE:<len>`, then **read** the STORAGE characteristic (Android does the long read automatically) |
| `CLEAN_OLD_OTA` | erase the inactive OTA slot | only after boot confirmation (about 15 s uptime). `OK:CLEAN_OLD_OTA:STARTED`, then `EVT:CLEAN_DONE` / `EVT:CLEAN_FAIL`. Errors `NOT_CONFIRMED`, `NO_IMAGE` |
| `DELETE_FILE:<path>` | delete a LittleFS file (or empty dir) | path starts with `/`, max 64 chars, no `..`. Errors `NOT_FOUND`, `NO_FS`, `BAD_ARG`, `FAIL` |
| `STREAM_START` / `STREAM_STOP` | enter / leave live-frame mode | |

Error codes: `AUTH`, `DENIED`, `LOCKED`, `BAD_ARG`, `UNKNOWN`, `BUSY_STREAM`, `BUSY_OTA`, `BATT_LOW`, `ALREADY_ON`, `NOT_CONFIRMED`, `NO_IMAGE`, `NO_FS`, `NOT_FOUND`, `FAIL`.

Async events on CMD: `EVT:STREAM_STOP:<TIMEOUT|LOCAL|APP|DISCONNECT>`, `EVT:WIFI_ON:<ip>`, `EVT:WIFI_OFF:<FAIL|IDLE|LOST|BATT|OTA>`, `EVT:CLEAN_DONE`, `EVT:CLEAN_FAIL`.

Guards: Wi-Fi toggles, `DELETE_FILE`, `CLEAN_OLD_OTA` and OTA start are refused while streaming. Wi-Fi ON is refused below 3.60 V or after a brown-out reset. OTA is refused below 3.70 V and aborted if the battery stays under 3.40 V for 3 s.

## 5. STATUS JSON (read / notify, about 190 bytes)

```json
{"v":"1.0.0","mode":"PET","mood":"NEUTRAL","scr":1,"bat":87,"mv":3987,"wifi":"OFF","ip":"",
 "strm":0,"ota":"idle","heap":187432,"up":123,"badge":"ADI","auth":1}
```
`mode`: PET/KEY/MENU/TOOL. `scr`: 1 screen on. `bat`: percent or -1 if no battery sensing. `wifi`: OFF/CONN/ON. `ota`: idle/rx/wifi/clean. `up`: seconds. Request MTU 247 first, otherwise notifications are truncated.

## 6. STORAGE JSON (long read)

```json
{"flash":{"chip":4194304,"slot":1966080,"sketch":1234567,"sketchFree":731513},
 "heap":{"free":187432,"min":150112},
 "ota":{"active":"app0","standby":"app1","standbyUsed":true,"state":"valid","confirmed":true,"canClean":true},
 "fs":{"ok":true,"total":131072,"used":4096,"free":126976,"files":[{"p":"/notes.txt","s":120}],"more":false}}
```
`state` is the running image state (`new pending valid invalid aborted undef n/a`). `canClean` is true only when the running image is confirmed, the standby slot holds an image, and nothing else is busy. `files` lists at most 10 files up to 3 directory levels, `more` flags truncation.

## 7. Live frame streaming

1. `STREAM_START`, wait for `OK:STREAM_START`.
2. Send frames on STREAM with **Write No Response**. One frame = 1024 bytes in the **native SSD1306 page layout**: `buf[x + (y/8)*128]`, bit `y%8` set = pixel on (LSB is the top pixel of the page).
3. A frame is split into chunks. Each packet: `[seq u8][offset u16][flags u8][payload...]`, payload at most `MTU-3-4` (240 at MTU 247). `offset` is the byte position inside the frame. `seq` is the same for all chunks of a frame and increments by 1 per frame (wraps at 256). `flags` bit0 = RESET: forget sequence state (set it on the first frame after START).
4. Guards: a frame whose first chunk has a stale or duplicate `seq`, out-of-order chunks, or overruns are dropped silently. No frame completed for **2 s** (counted from START too) gives `EVT:STREAM_STOP:TIMEOUT` and the device falls back to its offline UI. Disconnect also stops it. Button 1 click stops it locally.

```kotlin
fun packFrame(bitmap: Bitmap): ByteArray {            // 128x64, already 1-bit thresholded
    val out = ByteArray(1024)
    for (x in 0 until 128) for (y in 0 until 64)
        if (Color.red(bitmap.getPixel(x, y)) > 127) out[x + (y / 8) * 128] =
            (out[x + (y / 8) * 128].toInt() or (1 shl (y % 8))).toByte()
    return out
}
fun sendFrame(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic, frame: ByteArray, seq: Int, reset: Boolean, mtu: Int) {
    val max = mtu - 3 - 4
    var off = 0
    while (off < frame.size) {
        val n = minOf(max, frame.size - off)
        val pkt = ByteArray(4 + n)
        pkt[0] = seq.toByte(); pkt[1] = (off and 0xFF).toByte(); pkt[2] = (off shr 8).toByte()
        pkt[3] = if (reset && off == 0) 1 else 0
        System.arraycopy(frame, off, pkt, 4, n)
        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        // wait for onCharacteristicWrite before the next write (Android flow control)
        write(gatt, ch, pkt)
        off += n
    }
}
```
Expect roughly 8-15 fps over a good link (5 packets per frame). Keep the connection priority at HIGH while streaming.

## 8. BLE OTA

All OTA traffic needs `AUTH` first. Firmware image = the `.bin` from "Export compiled binary" (the app-only file, not `.merged.bin`).

**OTA_CTRL write opcodes** (binary):

| Opcode | Meaning | Payload |
|---|---|---|
| `0x01` BEGIN | start (30 bytes total) | `[0x01]["ADIO"][proto u8 = 1][totalSize u32][crc32 u32][fwVersion char[16], NUL padded]` |
| `0x02` END | finish, verify, commit | none. Send only after the ACK with `written == totalSize` |
| `0x03` ABORT | cancel | none |
| `0x04` QUERY | ask for state | none |

`crc32` is the standard zlib CRC-32 of the whole `.bin` (`java.util.zip.CRC32`). `fwVersion` is `major.minor.patch`, older than the running version is rejected (`OTA_ALLOW_DOWNGRADE` to change).

**OTA_CTRL notifications:**

| Opcode | Meaning | Payload |
|---|---|---|
| `0x80` READY | BEGIN accepted | `[chunk u16][window u8]`: payload bytes per packet (`min(MTU-3,244)-2`), max unacknowledged packets (16) |
| `0x81` ACK | progress | `[nextSeq u16][written u32]`, every 8 packets, at the end, and re-sent every 500 ms of silence |
| `0x82` DONE | verified and committed | none. Device reboots about 1.5 s later |
| `0x83` ABORTED | abort done | none |
| `0x84` STATE | reply to QUERY when idle | `[0]` |
| `0x8E` ERROR | failed, transfer aborted | `[code u8]` |
| `0x8F` NAK | gap seen | `[expectedSeq u16]`: resend from there |

**OTA_DATA packet** (Write No Response): `[seq u16][payload <= chunk]`, `seq` starts at 0 and increments per packet. Duplicates are ignored, a gap triggers one NAK.

**Flow:** subscribe to OTA_CTRL notifications, send BEGIN, wait READY, stream packets keeping `sentSeq - ackedSeq <= window`, wait for the ACK with `written == totalSize`, send END, wait DONE, then reconnect after the reboot. No packet for 10 s aborts with `OE_TIMEOUT`.

**Validation done on the device before the image is committed:** BEGIN magic `ADIO` + protocol 1; size between 64 KB and the standby slot size; declared version not older than the running one; first 128 bytes checked for ESP image magic `0xE9`, chip id ESP32, app-descriptor magic `0xABCD5432`, secure version not lower than the running one; the stream must contain the identity tag `ADI-DESKPET-FW` (rejects foreign firmware); received size equals declared size; CRC-32 matches. Only then `Update.end()` is called.

| Error | Code | Error | Code |
|---|---|---|---|
| battery low | 1 | CRC mismatch | 8 |
| streaming active | 2 | timeout | 9 |
| bad header / magic | 3 | Wi-Fi OTA running | 10 |
| bad size | 4 | version rejected | 11 |
| busy | 5 | identity tag missing | 12 |
| not authenticated | 6 | ring overflow (app too fast) | 13 |
| flash / Update error | 7 | incomplete | 14 |
| unknown opcode | 15 | battery dropped during OTA | 16 |

```kotlin
fun beginPacket(size: Int, crc: Long, ver: String): ByteArray =
    ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(0x01); put("ADIO".toByteArray(Charsets.US_ASCII)); put(1)
        putInt(size); putInt(crc.toInt())
        put(ver.toByteArray(Charsets.US_ASCII).copyOf(16))
    }.array()
// crc: CRC32().apply { update(bin) }.value
```

**Rollback and slot cleanup.** The sketch keeps a new image in "pending verify" until it has run 15 s with BLE up, then calls `esp_ota_mark_app_valid_cancel_rollback()`. A crash or watchdog reset before that boots the previous slot (needs an arduino-esp32 build with app rollback enabled, otherwise the slot is simply treated as confirmed after 15 s). `CLEAN_OLD_OTA` erases the standby slot in 16 KB steps with the watchdog fed, and is refused until the running image is confirmed, because it removes the rollback target.

## 9. Wi-Fi OTA backup

`WIFI:ON:...` then `EVT:WIFI_ON:<ip>`. Open `http://<ip>/`, user `adi`, password `APP_SECRET`, choose the `.bin`. The same image checks apply (header, identity tag). Wi-Fi switches itself off after 3 minutes without activity, on connect failure (20 s), on link loss or on low battery. Credentials stay in RAM only, `WiFi.persistent(false)`, and are wiped on `WIFI:OFF`. Starting BLE OTA turns Wi-Fi off first.

## 10. On-device controls

| Input | PET | KEY | MENU | Active tool |
|---|---|---|---|---|
| Head touch | Happy | cycle badge style (on another card: back to badge) | none | start / pause (coin: toss) |
| Left tap | Shy | previous card | up | stopwatch lap, timer 5m/10m preset, pomodoro skip phase |
| Left x3 in 600 ms | open MENU | open MENU | close MENU | back to MENU |
| Right tap | Angry | next card | down | none |
| Right hold 800 ms | none | coin toss | open selected tool | reset |
| Button 1 click | none | none | back | back to MENU |
| Button 1 hold 600 ms (acts on release) | toggle PET and KEY | same | same | same |
| Button 2 click | screen off / wake (any mode) | | | |
| Button 1 + 2 held 2 s | safe restart | | | |

The tap actions of Left fire immediately, so the first two taps of a triple tap also act (harmless: Shy, previous card, menu up). Taps closer than 220 ms (buttons 250 ms) are ignored, a contact held over 5 s is treated as pocket contact and ignored, and while the screen is off only Button 2 responds. MENU closes after 10 s idle. Timers and the stopwatch keep running in the background and flash `TIME UP!` on any screen.

## 11. Android integration notes

- Permissions: `BLUETOOTH_SCAN` + `BLUETOOTH_CONNECT` (Android 12+), location only below 12. Use a foreground service for long OTA or streaming.
- Flow: scan for the service UUID, `createBond()` (system asks for the 6-digit passkey), `connectGatt`, `discoverServices`, `requestMtu(247)`, `requestConnectionPriority(HIGH)`, enable notifications on CMD, STATUS, OTA_CTRL (write the CCCD, one at a time), `HELLO`, `AUTH`.
- Android allows one GATT operation at a time: queue every read, write and descriptor write and continue in the callbacks. For Write No Response wait for `onCharacteristicWrite` between packets.
- STORAGE JSON is longer than one MTU: call `readCharacteristic` once, Android issues the follow-up Read Blob requests itself.
- After `DONE` the device reboots: expect a disconnect, reconnect, then `HELLO` to read the new version.

## 12. Honest limits and bring-up checklist

- Written against the Arduino ESP32 API and syntax-checked on a PC with stub headers for core 2.x and 3.x paths, CRC-32 and the identity-tag matcher were unit-tested. **It has not been run on a real ESP32**, so expect small fixes on first flash.
- First flash: check the OLED shows the splash, touch pads react, then pair and `AUTH`, check STATUS, `GET_STORAGE`, a streamed test frame, and finally a BLE OTA of a trivially changed build (bump `FW_VERSION`).
- Battery percentage is a voltage estimate, charging state is not detected (TP4056 CHRG/STDBY pins are not wired in this layout).
- `BLE_PASSKEY` and `APP_SECRET` are compile-time constants shared by all units. A per-device secret would need a provisioning step.
