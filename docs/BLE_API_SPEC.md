# ECHO OS pet: BLE API, OTA and integration spec

Firmware: `esp32-firmware/` (PlatformIO, ESP32-C3, NimBLE) v1.0.0, protocol version 1. The Android app in `app/` implements this spec.
All multi-byte integers are **little endian**. All text is ASCII, UTF-8 is not supported on the OLED.

## 1. Hardware lock, pins, build settings

| Function | GPIO | Notes |
|---|---|---|
| OLED SDA / SCL | 6 / 7 | SSD1306 0x3C, 128x64 |
| Touch Top / Left / Right | 3 / 4 / 5 | active HIGH (1.1.0 had 5 / 3 / 4; swap the three `PIN_TOUCH_*` lines in `config.h` if your wiring is the old one), internal pull-down |
| Button 1 / Button 2 | 0 / 1 | active LOW, internal pull-up. Button 1 also wakes from deep sleep |
| Battery ADC | 2 | 100k + 100k divider, 3.30 V = 0 %, 4.20 V = 100 %. Under 2.5 V = nothing wired = unknown, no guard trips. GPIO 2 is a C3 strapping pin: keep the divider high impedance at reset |
| Buzzer / vibration / mic SD | 10 / 20 / 21 | phase 2, disabled by `ENABLE_SOUND`, `ENABLE_VIBRATION`, `ENABLE_MIC` |

Locked values (`config.h`): BLE passkey and app secret `276403`, Wi-Fi backup access point `ECHO-BOT` / `@alok1122` (192.168.4.1), OTA header key `ECHO_OTA_2026`, `display.setTextWrap(false)`.

Build: `pio run -d esp32-firmware` (board `esp32-c3-devkitm-1`, `min_spiffs.csv` = two 1.9 MB OTA slots + 128 KB LittleFS). CI publishes `echo_firmware.bin` (OTA, app only) and `echo_factory.bin` (first USB flash at offset 0x0).

## 2. Security model (two layers)

1. **BLE pairing**: LE Secure Connections, static passkey `276403` typed on the phone (the pet has no display, so the phone is the only place it is entered), bonding on. Every app characteristic needs an encrypted, MITM-protected link.
2. **App handshake**: after connecting, send `AUTH:276403` on CMD. Until it succeeds only `HELLO` and `AUTH` work, and stream, OTA and notification writes are ignored. 3 wrong tries disconnects and locks AUTH for 30 s.

The passkey and secret are compile-time constants shared by all units (`BLE_PASSKEY`, `APP_SECRET` in `config.h`).
The older wake service (`4fafc201-...`, characteristic `beb5483e-...`, write `PIN:276403|CMD:WIFI_ON` or `|CMD:WIFI_OFF`) is kept unchanged for existing clients. It needs no pairing.

## 3. GATT table

Device name `ECHO-BOT` (in the scan response). The advertisement carries the app service UUID. Request **MTU 247**.

| Name | UUID | Properties | Use |
|---|---|---|---|
| Service | `a1d1c0de-0001-4e7b-9a30-5d3b0c9e1a00` | | |
| CMD | `a1d1c0de-0002-4e7b-9a30-5d3b0c9e1a00` | Write, Notify | text commands in, `OK:`/`ERR:`/`EVT:` replies out |
| STATUS | `a1d1c0de-0003-4e7b-9a30-5d3b0c9e1a00` | Read, Notify | live JSON, notified every 5 s and on change (not while streaming or updating) |
| STORAGE | `a1d1c0de-0004-4e7b-9a30-5d3b0c9e1a00` | Read (long) | storage JSON, filled by `GET_STORAGE` |
| STREAM | `a1d1c0de-0005-4e7b-9a30-5d3b0c9e1a00` | Write No Response | 128x64 frames |
| OTA_CTRL | `a1d1c0de-0006-4e7b-9a30-5d3b0c9e1a00` | Write, Notify | OTA control and notifications (binary) |
| OTA_DATA | `a1d1c0de-0007-4e7b-9a30-5d3b0c9e1a00` | Write No Response | OTA firmware chunks (binary) |

## 4. Commands (CMD characteristic, UTF-8, max 128 bytes)

Replies arrive as CMD notifications: `OK:<NAME>[:info]` or `ERR:<CODE>:<NAME>`. Commands are case-insensitive.

| Command | Effect | Reply / notes |
|---|---|---|
| `HELLO` | identify | `OK:HELLO:ECHO-OS-FW:1.1.0:1:<authed 0/1>` (tag, fw, proto, authed). Works before AUTH |
| `AUTH:<secret>` | unlock session | `OK:AUTH`, `ERR:DENIED:AUTH`, `ERR:LOCKED:AUTH` |
| `MOOD:<state>` | show a face for 5 s | `IDLE HAPPY SURPRISED DIZZY ANGRY LOOK_LEFT LOOK_RIGHT WINK WHISTLE TICKLE SLEEP DJ BROW` (`NEUTRAL` = `IDLE`). `ERR:BUSY_STREAM` while streaming |
| `MODE:<HOME\|MENU>` | go to the face screen or the Nokia menu | `PET` is accepted as `HOME` |
| `TEXT:<message>` | popup on the face screen for 5 s | 1-60 printable ASCII, `"` and `\` are dropped |
| `SLEEP:<0\|1>` | `1` display off (battery saver), `0` on | any button or touch also wakes it (that first press is swallowed) |
| `TIME:<unix>[:<tzMinutes>]` | set the clock | e.g. `TIME:1796000000:330` for IST. Shown on the face screen (top left) and the Battery & Sys screen. Not persisted |
| `TIMER:START[:<min>]` | start the study timer, no value resumes | 0-1440 min. `TIMER:PAUSE`, `TIMER:RESET` |
| `ALARM:<min>` | countdown alarm, `0` cancels | 0-1440 min. Rings with a full-screen flash until a key is pressed |
| `MUTE:<0\|1>`, `KEYLOCK:<0\|1>` | switches | key lock blocks the touch sensors only |
| `GET_STATUS` | force a STATUS notify | |
| `WIFI:ON` | start the fixed `ECHO-BOT` hotspot | `OK:WIFI_ON:192.168.4.1` and `EVT:WIFI_ON:192.168.4.1`. Extra arguments (`WIFI:ON:<ssid>:<pass>`) are accepted but ignored: the credentials are locked. Errors `BUSY_STREAM`, `BUSY_OTA`, `BATT_LOW`, `FAIL` |
| `WIFI:OFF` | stop the hotspot | `OK:WIFI_OFF`. Also automatic after 10 min idle |
| `GET_STORAGE` | build storage JSON | `OK:GET_STORAGE:<len>`, then **read** the STORAGE characteristic (Android does the long read automatically) |
| `CLEAN_OLD_OTA` | erase the inactive OTA slot | only after boot confirmation (about 15 s uptime). `OK:CLEAN_OLD_OTA:STARTED`, then `EVT:CLEAN_DONE` / `EVT:CLEAN_FAIL`. Errors `NOT_CONFIRMED`, `NO_IMAGE`, `BATT_LOW` |
| `DELETE_FILE:<path>` | delete a LittleFS file (or empty dir) | path starts with `/`, max 64 chars, no `..`. Errors `NOT_FOUND`, `NO_FS`, `BAD_ARG`, `FAIL` |
| `STREAM_START` / `STREAM_STOP` | enter / leave live-frame mode | |

Error codes: `AUTH`, `DENIED`, `LOCKED`, `BAD_ARG`, `UNKNOWN`, `BUSY_STREAM`, `BUSY_OTA`, `BATT_LOW`, `NOT_CONFIRMED`, `NO_IMAGE`, `NO_FS`, `NOT_FOUND`, `FAIL`.

Async events on CMD: `EVT:TIMER_DONE:<minutes>` (new in 1.1.0, study timer finished), `EVT:STREAM_STOP:<TIMEOUT|DEVICE|APP|DISCONNECT>`, `EVT:WIFI_ON:<ip>`, `EVT:WIFI_OFF:DEVICE`, `EVT:CLEAN_DONE`, `EVT:CLEAN_FAIL`.

Guards: Wi-Fi toggles, `DELETE_FILE`, `CLEAN_OLD_OTA` and OTA start are refused while streaming. Wi-Fi ON is refused below 10 % battery, OTA and slot cleaning below 20 % (`BAT_MIN_OTA_PCT`). With `BATTERY_MONITOR 0` the percentage is fixed at 100, so these guards cannot trip.

## 5. STATUS JSON (read / notify, about 190 bytes)

```json
{"v":"1.1.0","mode":"HOME","mood":"IDLE","scr":1,"bat":100,"mv":0,"wifi":"OFF","ip":"",
 "strm":0,"ota":"idle","heap":187432,"up":123,"mute":0,"lock":0,"tmr":1500,"run":0,"clk":"12:34","auth":1}
```
`mode`: HOME MENU TIMER STOPWATCH ALARM TOOLS COIN DICE BREATH SYS OTA STREAM (the screen). `scr`: 1 display on. `bat`: percent from the 8 s moving average of GPIO 2 (3.20 V = 0 %, 4.20 V = 100 %), or **-1 = unknown** (no battery wired, or `BATTERY_MONITOR 0`). Old apps show -1 as "-1%", the 1.1.0 app shows "n/a". `mv`: averaged battery millivolts, 0 if unknown. `wifi`: OFF or AP. `ota`: idle/rx/wifi/clean. `tmr`: study timer seconds left, `run` 1 if counting. `clk`: `HH:MM` or `--:--` until `TIME:`. `up`: seconds. Request MTU 247 first, otherwise notifications are truncated.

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
4. Guards: a frame whose first chunk has a stale or duplicate `seq`, out-of-order chunks, or overruns are dropped silently. No frame completed for **2 s** (counted from START too) gives `EVT:STREAM_STOP:TIMEOUT` (any stream packet counts as keep-alive) and the device falls back to its offline UI. Disconnect also stops it. Button 1 click or a Left touch stops it locally (`EVT:STREAM_STOP:DEVICE`).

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

All OTA traffic needs `AUTH` first. Firmware image = `echo_firmware.bin` (PlatformIO `firmware.bin`, app only, not the factory image).

**OTA_CTRL write opcodes** (binary):

| Opcode | Meaning | Payload |
|---|---|---|
| `0x01` BEGIN | start (30 bytes total) | `[0x01]["ADIO"][proto u8 = 1][totalSize u32][crc32 u32][fwVersion char[16], NUL padded]` |
| `0x02` END | finish, verify, commit | none. Send only after the ACK with `written == totalSize` |
| `0x03` ABORT | cancel | none |
| `0x04` QUERY | ask for state | none |

`crc32` is the standard zlib CRC-32 of the whole `.bin` (`java.util.zip.CRC32`). `fwVersion` is `major.minor.patch`, older than the running version is rejected .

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

**Validation done on the device before the image is committed:** BEGIN magic `ADIO` + protocol 1; size between 64 KB and the standby slot size; declared version not older than the running one; first 128 bytes checked for ESP image magic `0xE9`, chip id ESP32-C3 (5), app-descriptor magic `0xABCD5432`; the stream must contain the identity tag `ECHO-OS-FW` (rejects foreign firmware); received size equals declared size; CRC-32 matches. Only then `Update.end()` is called.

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

**Rollback and slot cleanup.** The firmware keeps a new image in "pending verify" until it has run 15 s with BLE up, then calls `esp_ota_mark_app_valid_cancel_rollback()`. A crash or watchdog reset before that boots the previous slot (needs an arduino-esp32 build with app rollback enabled, otherwise the slot is simply treated as confirmed after 15 s). `CLEAN_OLD_OTA` erases the standby slot in 16 KB steps with the watchdog fed, and is refused until the running image is confirmed, because it removes the rollback target.

## 9. Wi-Fi backup OTA

`WIFI:ON` (or the device menu: Battery & Sys > Top = Wi-Fi) starts a WPA2 hotspot `ECHO-BOT`, password `@alok1122`, address `192.168.4.1`. It never joins another network and nothing is saved to flash. REST API (JSON):

| Route | Use |
|---|---|
| `GET /status` | battery, mood, timer, flash and cache sizes |
| `POST /control` | `{"action":"MOOD","value":"DJ"}`, `TIMER_START`, `TIMER_PAUSE`, `TIMER_RESET`, `MUTE`, `KEY_LOCK`, `TEXT`, `ALARM` |
| `POST /wifi` | `{"enabled":false}` switches the hotspot off |
| `POST /clean` | wipes LittleFS, confirms the running image |
| `POST /update` | multipart upload of `echo_firmware.bin`, header `X-OTA-Key: ECHO_OTA_2026` |

```
curl -H "X-OTA-Key: ECHO_OTA_2026" -F "firmware=@echo_firmware.bin" http://192.168.4.1/update
```
The upload is checked for the ESP image magic, chip id ESP32-C3 and the `ECHO-OS-FW` identity tag, and refused below 20 % battery or while a BLE update or stream runs. The hotspot switches itself off after 10 minutes without activity. Starting a BLE update turns it off first.

## 10. On-device controls

| Input | Home (face) | Menu screens | Stream |
|---|---|---|---|
| Top touch | tap: surprised, hold: happy, x3: dizzy | next item | none |
| Left touch | tap: look left, x2: wink, hold: angry ("HAATH HATAO") | back | back = stop stream |
| Right touch | tap: look right, x2: whistle, hold: tickle, hold 2.5 s: angry ("DOOR RAHO") | open / select | none |
| Button 1 | click: open menu, x2: mute, hold 1.5 s: deep sleep | click: back | click: stop stream |
| Button 2 | click: key lock, hold 2.5 s: restart | click: next, x2: open (Nokia style two-button menu) | none |

Menu: Study Timer (15/25/45/60), Stopwatch, Study Alarm (countdown), Mini-Tools (coin, dice, breathing), Battery & Sys (Top = Wi-Fi on/off, Right = OTA info). While a study timer runs the face wears focus glasses. While the display is off (`SLEEP:1`) the first press only wakes it.

## 11. Android integration notes

- Permissions: `BLUETOOTH_SCAN` + `BLUETOOTH_CONNECT` (Android 12+), location only below 12. Use a foreground service for long OTA or streaming.
- Flow: scan for the service UUID, `createBond()` (system asks for the passkey 276403), `connectGatt`, `discoverServices`, `requestMtu(247)`, `requestConnectionPriority(HIGH)`, enable notifications on CMD, STATUS, OTA_CTRL (write the CCCD, one at a time), `HELLO`, `AUTH` (secret `276403`).
- Android allows one GATT operation at a time: queue every read, write and descriptor write and continue in the callbacks. For Write No Response wait for `onCharacteristicWrite` between packets.
- STORAGE JSON is longer than one MTU: call `readCharacteristic` once, Android issues the follow-up Read Blob requests itself.
- After `DONE` the device reboots: expect a disconnect, reconnect, then `HELLO` to read the new version.

## 12. Honest limits and bring-up checklist

- Written against NimBLE-Arduino 1.4.3 and the Arduino ESP32 2.0.x core (PlatformIO `espressif32@6.9.0`). The firmware was syntax-checked on a PC against stub headers (NimBLE signatures were checked against the real 1.4.3 headers), and CRC-32, the identity-tag matcher and the clock formatter were unit-tested. **It has not been built with PlatformIO or run on a real ESP32-C3**, so expect small fixes on first flash. The Android app has not been compiled here either, the first GitHub Actions run is the real test.
- First flash: check the OLED shows the splash, touch pads react, then pair and `AUTH`, check STATUS, `GET_STORAGE`, a streamed test frame, and finally a BLE OTA of a trivially changed build (bump `FW_VERSION` in `config.h`, the app's version field must be the same or newer).
- App rollback (`esp_ota_mark_app_valid_cancel_rollback`) only protects against a bad image if the Arduino core was built with app rollback enabled, which the stock core is not. Without it the slot is simply treated as confirmed after 15 s.
- Battery percentage is a voltage estimate and only exists with `BATTERY_MONITOR 1`. Charging state is not detected.
- The passkey, app secret and Wi-Fi password are fixed in the source and shared by every unit built from it.

## 13. What changed in 1.1.0 (nothing removed, nothing renamed)

Every 1.0.0 command, characteristic, JSON key and OTA opcode is unchanged. A 1.0.0 app works with 1.1.0 firmware and the other way round.

| Area | Change |
|---|---|
| New event | `EVT:TIMER_DONE:<minutes>` on CMD when a study timer (15/25/45/60) ends, only sent while a client is authenticated. The pet also plays a confetti animation for 7 s and wakes the screen. |
| `TIME:<unix>[:<tzMin>]` | unchanged. The 1.1.0 app now sends it automatically right after `OK:AUTH`, so `clk` turns from `--:--` to `HH:MM` at once. |
| Battery | `bat` and `mv` are real now (see section 5). Below 15 % (back above 18 %) the pet shows sleepy drooping eyes, a blinking battery icon and a popup every minute. With no battery wired `bat` is -1 and no battery guard blocks anything. The existing guards (Wi-Fi under 10 %, OTA under 20 %) now see the real value. |
| Auto-sleep | 2 minutes (was 40 s) without touch, button or a BLE command: slow breathing Zzz eyes and OLED contrast dimmed. Any touch or button wakes it with a surprised blink and restores the contrast. `GET_*`, `HELLO`, `AUTH`, `TIME` do not count as activity, so status polling does not keep the pet awake. A running timer, an alarm or a stream prevents sleep. |
| Now Playing | no new command. The app draws the song screen itself and sends it through the normal `STREAM_*` frames, after `MOOD:DJ`. |
| Pixel pad | no new command, it is the `STREAM_*` path (section 7). |

Command table (old and new together): `HELLO`, `AUTH:<secret>`, `MOOD:<name>`, `MODE:<HOME|PET|MENU>`, `TEXT:<msg>`, `SLEEP:<0|1>`, `TIME:<unix>[:<tz>]`, `TIMER:START[:min]|PAUSE|RESET`, `ALARM:<min>`, `MUTE:<0|1>`, `KEYLOCK:<0|1>`, `GET_STATUS`, `WIFI:ON|OFF`, `GET_STORAGE`, `CLEAN_OLD_OTA`, `DELETE_FILE:<path>`, `STREAM_START`, `STREAM_STOP`. Events: `EVT:TIMER_DONE`, `EVT:STREAM_STOP`, `EVT:WIFI_ON`, `EVT:WIFI_OFF`, `EVT:CLEAN_DONE`, `EVT:CLEAN_FAIL`.

Hardware note: the battery divider sits on GPIO 2, which is an ESP32-C3 strapping pin. With 100k/100k it normally boots fine. If the board ever fails to boot with the battery connected, add a 100 nF capacitor from GPIO 2 to GND or move the divider to another ADC pin (GPIO 0 to 4 are ADC1, but 0, 1, 3, 4, 5 are already used).

## 14. What is new in 1.2.0 (nothing removed, nothing renamed)

Pages on the home screen (Button 1 click = next page, double = menu, triple = mute; Button 2 = page action):

| Page | Content | Button 2 |
|---|---|---|
| 1 Eyes | moods, idle look-around, yawn after 90 s idle | poke / double = key lock |
| 2 Clock | big HH:MM, date, battery % and voltage, BLE icon | 12/24 h |
| 3 Pomodoro | 25 min, progress bar | click start/pause, double reset (Top touch also start/pause) |
| 4 Notes | `.txt` files from LittleFS, 20 columns x 5 rows | click next, double previous (Left/Right touch scroll) |

Gestures on the eyes page: double tap Top = wink, hold Top 2.5 s = purr (happy), Left + Right together = tickle/dizzy.

Power: battery averaged over 8 s, exact voltage in STATUS. Dim and sleep after 2 minutes, instant wake. Below 3.30 V for 10 s the pet shows "BATTERY EMPTY" and goes into deep sleep (OLED off, wake with Button 1 or 2).

New commands:

| Command | Reply | Notes |
|---|---|---|
| `FILE:BEGIN:<name>:<size>` | `OK:FILE_BEGIN` | name `[A-Za-z0-9_.-]`, max 24. `*.txt` 1-4096 B, `boot.bin` exactly 1024 B, `anim.bin` multiple of 1024, max 32768 |
| `FILE:DATA:<hex>` | `OK:FILE_DATA:<got>` | up to 48 bytes (96 hex chars), send the next one only after the reply |
| `FILE:END:<crc32 hex>` | `OK:FILE_END:<name>` | zlib CRC32; written to `/up.tmp`, checked, renamed. 6 KB always stay free |
| `FILE:ABORT` | `OK:FILE_ABORT` | also on disconnect and after 15 s idle |
| `ANIM:PLAY[:fps]` / `ANIM:STOP` | `OK:ANIM_...` | plays `/anim.bin` (fps 1-25); any key or touch stops it |
| `SCHED:SLEEP:<HH:MM\|OFF>` / `SCHED:WAKE:<HH:MM\|OFF>` | `OK:SCHED_...` | saved on the pet; runs only after the clock was synced |
| `GET_SCHED` | `OK:GET_SCHED:22:30\|05:30` | `--` = off |
| `NOTIF:<W\|T\|C\|N>:<sender>` | `OK:NOTIF` or `OK:NOTIF:SKIP` | 5 s banner with icon (W WhatsApp, T Telegram, C call, N other) |

Errors for FILE: `BAD_ARG`, `NO_SPACE`, `SIZE`, `CRC`, `TOO_BIG`, `BUSY_STREAM`, `BUSY_OTA`, `NO_FS`, `NO_FILE`, `FAIL`.
`/boot.bin` is shown for about 1.2 s at power on. Wi-Fi credentials are still never stored; only the two schedule times use Preferences.

## 15. What is new in 1.3.0: telemetry and Device Monitor (nothing removed, nothing renamed)

Telemetry rides on the existing CMD notifications as `TEL:<json>` (no new GATT characteristic, so a phone with a cached service table keeps working after the update). Every packet is a compact JSON object under 236 bytes, so `TEL:` + JSON fits one notification at MTU 247. The app splits the `TEL:` lines off before its command handlers. Telemetry never counts as activity, so it cannot keep the pet awake.

Control:

| Command | Reply | Notes |
|---|---|---|
| `MON:ON` | `OK:MON:ON` or `ERR:MTU:MON` | starts telemetry and renews a 12 s lease. The app repeats it every 5 s; if it stops, the pet stops by itself |
| `MON:OFF` | `OK:MON:OFF` | stops telemetry |
| `MON:ONCE` | `OK:MON:ONCE` | one full set of packets now (lease 3 s) |
| `CPU:80` / `CPU:160` | `OK:CPU:<mhz>` | CPU clock, not saved: the firmware starts at 80 MHz after every reset. Bluetooth and the OLED bus keep working at 80 |
| `RESTART` | `OK:RESTART` | reboots the pet after 0.6 s (refused with `ERR:BUSY_OTA:RESTART` during OTA or an upload) |
| `WIFI:ON` / `WIFI:OFF`, `SLEEP:0` / `SLEEP:1` | unchanged | used by the quick buttons |

An older firmware answers `MON:` with `ERR:UNKNOWN:CMD`; the app then shows "Needs firmware 1.3.0".

Packets (all keys are short on purpose; memory values are KB):

| `t` | Rate | Keys |
|---|---|---|
| 1 live | 2 s | `bv` battery mV, `bp` percent (-1 none), `bs` C charging / D on battery / L low / N none, `tc` die temperature C, `mhz`, `up` uptime s, `ht` heap total, `hp` free, `hm` lowest free ever, `hx` biggest free block, `rs` RSSI dBm (0 unknown), `mtu`, `wf` OFF/AP, `clk` HH:MM:SS |
| 2 io | 2 s and at once when a pin changes | `io` bit mask (1 Top GPIO 3, 2 Left GPIO 4, 4 Right GPIO 5, 8 Next GPIO 0, 16 Select GPIO 1; 1 = touched or pressed), `tn` [top,left,right] tap counters, `scr` screen, `pg` EYES/CLOCK/POMO/NOTES/MUSIC, `md` mood, `ct` OLED contrast 0-255 (0 = display off), `sl` 1 = pet asleep, `ol` 1 = OLED answers on I2C |
| 3 system | 10 s | `fw`, `chip`, `rr` reset reason (POWERON, SW_RESET, WDT, BROWNOUT, DEEPSLEEP, PANIC, EXT), `bc` boot count, `fl` flash, `sk` firmware size, `fo` free OTA space, `ap` active partition, `fsT`/`fsU`/`fsF` LittleFS total/used/free, `mac`, `ip` |
| 4 files | 10 s | `p` page, `np` pages, `n` total files, `f` [[name, bytes], ...] 4 per page |

Example live packet: `{"t":1,"bv":3920,"bp":69,"bs":"D","tc":41.5,"mhz":160,"up":3725,"ht":292,"hp":175,"hm":146,"hx":107,"rs":-58,"mtu":247,"wf":"OFF","clk":"12:03:44"}`

Pausing: the app sends `MON:OFF` when it goes to the background or leaves the Control tab. While the pet sleeps (display off or sleeping face) it sends one last io packet with `sl:1` and then nothing until it wakes, then a full set. Nothing is sent during OTA, streaming or file uploads.

Honest limits: the battery state is a guess (the ADC cannot see a charger): a voltage rising 20 mV or more over 30 to 40 s reads as charging, a full cell on a charger reads as on battery. The die temperature is the chip's own sensor, a few degrees above the case. Tap counters count rising edges since boot. The boot counter is stored in Preferences (`echo`/`bc`); it is not a credential.

## 16. What is new in 1.4.0: music mode and track sync (nothing removed, nothing renamed)

The phone tells ECHO what it plays; ECHO draws the title (scrolls when longer than the window), 8 segmented equalizer bars with falling peak dots, and a status line (PLAYING / PAUSED + artist).

| Command | Reply | Notes |
|---|---|---|
| `MUS:PLAY:<title>\|<artist>` | `OK:MUS:PLAY` | enters or updates music mode. Title max 48, artist max 32 characters, printable ASCII (other bytes show as `?`). `MUS:PLAY` alone resumes. Refused with `ERR:BUSY_STREAM:MUS` / `ERR:BUSY_OTA:MUS`; answers `OK:MUS:SKIP` when the screen is off or a stored animation plays (a track change never wakes a sleeping pet) |
| `MUS:PAUSE` | `OK:MUS:PAUSE` (or `OK:MUS:IDLE` when not in music mode) | bars drop to a floor, pause icon. After 5 minutes paused the pet returns to the eyes |
| `MUS:STOP` | `OK:MUS:STOP` | back to the normal home screen |
| `MUS:BARS:<b1,...,b8>` | none | optional real levels 0 to 100; fresh for 1.5 s, then the simulated beat takes over again. Keep it under about 10 per second (the command queue has 8 slots) |

Events from the pet: `EVT:MUS_TOGGLE` (SELECT pressed while in music mode: the app plays or pauses the real player) and `EVT:MUS_EXIT` (NEXT pressed: the app stays out of music mode until the track changes or playback resumes).

Behaviour: music mode covers the home screen on every page; notification banners and popups still draw on top. While music is playing the pet does not fall asleep. Disconnecting, or starting the live stream (`STREAM_START`), leaves music mode; the app sends `MUS:PLAY` again after it reconnects or when `EVT:STREAM_STOP` arrives. Older firmware answers `ERR:UNKNOWN:CMD`; the app then stops sending.

Honest limits: Android does not let one app read the audio of another, so the bars are a simulated beat pattern, not the spectrum of the song. `MUS:BARS` is there for a source that really has levels. Only English letters, digits and punctuation show on the OLED; accents are stripped by the app, other scripts show as `?` and a title made only of such letters shows "Now playing".

App side: the existing notification-listener service reads the active media session (title, artist, play state) and `EchoApp` sends the commands even when the screen is off. Changes are held for 350 ms so title and state settle, the same state is never sent twice, and sends are at least 300 ms apart. Control tab, "Music sync" card: auto-sync switch, live preview, Send now, Pause / Resume (controls the real player), Stop music mode.

## 17. What is new in 1.5.0: new credentials and the touch mapper (nothing removed, nothing renamed)

New values (`config.h`): BLE passkey and app secret `276403` (`AUTH:276403`, legacy wake service `PIN:276403|CMD:WIFI_ON` / `|CMD:WIFI_OFF`), Wi-Fi hotspot `ECHO-BOT` / `@alok1122`. The OLED OTA screen shows `PASS: @alok1122`. Wherever the older sections above say `276403` or `@alok1122` they now describe 1.5.0; a pet still on 1.4.0 or older uses `849273` / `Echo#8492`.

Updating from 1.4.0: the app moves a saved secret of `849273` to `276403` on first start, so type `849273` in the Connect tab's App secret field, connect, flash 1.5.0 in the Update tab, then enter `276403`. Or flash `echo_factory.bin` over USB. A phone that is already bonded keeps its bond: the new passkey is only asked when pairing again (remove the pet in the phone's Bluetooth settings to force it).

Touch mapper: ten slots, each runs one action. Hold = 2 s. Three or more quick taps count as a double tap. Stored in Preferences namespace `echo_tmap` (one byte per slot, key = slot name), so it survives reboots and power-off. Defaults equal the 1.4.0 reactions.

| Command | Reply | Notes |
|---|---|---|
| `TMAP:GET` | `TMAP:{"v":1,"s":[10 action names in slot order]}` | slot order below |
| `TMAP:SET:<slot>:<action>` | `OK:TMAP` | saved at once. `ERR:BAD_ARG:TMAP` for an unknown name, `ERR:FAIL:TMAP` if the flash write failed, `ERR:BUSY_OTA:TMAP` during OTA or upload |
| `TMAP:RESET` | `OK:TMAP:RESET` | clears the namespace, defaults again |

Slots (in order, case-insensitive): `TOP_SINGLE`, `TOP_DOUBLE`, `TOP_HOLD`, `LEFT_SINGLE`, `LEFT_DOUBLE`, `LEFT_HOLD`, `RIGHT_SINGLE`, `RIGHT_DOUBLE`, `RIGHT_HOLD`, `COMBO` (Left + Right together).
Defaults: `MOOD_SURPRISED`, `MOOD_WINK`, `MOOD_PURR`, `MOOD_LOOK_LEFT`, `MOOD_WINK`, `MOOD_ANGRY`, `MOOD_LOOK_RIGHT`, `MOOD_WHISTLE`, `MOOD_TICKLE`, `MOOD_TICKLE`.
Actions: `NONE`, `NEXT_PAGE`, `PREV_PAGE`, `MOOD_HAPPY`, `MOOD_WINK`, `MOOD_ANGRY`, `MOOD_DIZZY`, `MOOD_TICKLE`, `MOOD_RANDOM`, `TIMER_TOGGLE`, `SLEEP_TOGGLE`, `MUSIC_TOGGLE` (sends `EVT:MUS_TOGGLE`), `MUTE_TOGGLE`, `SHOW_CLOCK`, plus five that keep the old reactions available: `MOOD_SURPRISED`, `MOOD_LOOK_LEFT`, `MOOD_LOOK_RIGHT`, `MOOD_WHISTLE`, `MOOD_PURR`.

Rules: the mapper works on every home page. Fixed page roles win over their slot: on the Pomodoro page Top single tap = start / pause, on the notes page Left / Right single tap = scroll. A touch on a sleeping (dimmed) pet only wakes it, like on a dark screen. In music mode `NEXT_PAGE`, `PREV_PAGE` and `SHOW_CLOCK` leave music mode. Not mapped any more: Top triple tap (was dizzy) and the 0.8 s "long" reactions; hold is now 2 s.
`PIN:` commands exist only on the legacy wake service. The main protocol authenticates once with `AUTH:<secret>`.

## 18. Boot animation (firmware 1.5.x)

`boot_anim.h` provides `playEchoBootAnimation(Adafruit_SSD1306&)`: orb + pulse ring, laser/diagonal sweep with sparks, then E-C-H-O slide-lock with `OS v<major.minor>` (from `FW_VERSION`) and a loading pulse bar (about 2.7 s, time based). It ends with a collapse to black; the normal idle eyes then start from `loop()`. A custom `/boot.bin` uploaded from the app still takes priority. No pinout, PIN or Wi-Fi changes.

## 19. Firmware 1.6.0: emotions, boot replay, brightness, faster link

New commands on the CMD characteristic (same queue, same `OK:` / `ERR:` replies). No new characteristic, so the phone's cached GATT table keeps working.

| Command | Reply | What it does |
|---|---|---|
| `EMO:<NAME>[:seconds]` | `OK:EMO:<NAME>` | Shows one of the 15 emotions and holds it (default 60 s, `0` = about a day). Wakes the pet and goes to the home screen. |
| `EMO:OFF` | `OK:EMO:OFF` | Back to the normal eyes (`MOOD:IDLE` does the same on every version). |
| `BOOT` | `OK:BOOT` | Plays the boot animation once (the main loop runs it, about 3 s). |
| `BRIGHT:<5-100>` | `OK:BRIGHT:<n>` | OLED brightness in percent. Not stored on the pet: the app sends it again after each connect. |

Emotion names, in this order: `ANGRY FRUSTRATED UNIMPRESSED SLEEPY SUSPICIOUS SQUINT FURIOUS FOCUSED ANNOYED SKEPTIC SAD WORRIED SCARED GLEE HAPPY`.
In the status JSON an emotion appears as `mood":"E_<NAME>"`.
Errors: `ERR:BAD_ARG:EMO|BRIGHT`, `ERR:BUSY_STREAM:EMO|BOOT`, `ERR:BUSY_OTA:EMO|BOOT`.

The connection interval the pet asks for is now 7.5-15 ms (was 15-30 ms).

### App 1.6 (connection and screens)
- Auto-connect: on launch the app scans for the remembered ECHO address (8 s windows, LOW_LATENCY) and connects the moment it is seen. Pause between tries: 1.5 s, growing by a quarter up to 3 s (slower in the background). It stays quiet after "Disconnect" or a wrong PIN.
- Header pill: Scanning... (amber pulse), Connecting..., Connected, Reconnecting..., Disconnected, Wrong PIN, Bluetooth off, Pair ECHO. A tap connects at once.
- Tabs: Control (live card + 15 emotions), GIF and Emoji (gallery, cyan preview, 8-12 fps, brightness, Send / STOP / CLEAR), Settings (live sensors, auto-connect, pair/forget, boot replay). Storage, Update, Pairing and the old Control and Stream screens open from Settings / the GIF tab.
