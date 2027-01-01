# ECHO OS Pet

Android app and ESP32-C3 firmware for the **ECHO-BOT** desk pet (OLED robot face, three touch sensors, two buttons).

| Folder | What |
|---|---|
| `app/` | Android app (Kotlin, no UI library, minSdk 29). AMOLED pitch-black UI with glass cards, controls the pet over BLE |
| `esp32-firmware/` | PlatformIO project for the ESP32-C3 (NimBLE, Adafruit SSD1306, LittleFS) |
| `docs/BLE_API_SPEC.md` | UUIDs, commands, JSON, stream and OTA protocol |

## Hardware lock

OLED SDA 6 / SCL 7, touch Top 3 / Left 4 / Right 5, buttons 0 and 1, battery on GPIO 2 (100k + 100k divider), passkey and app secret `276403`, Wi-Fi backup hotspot `ECHO-BOT` / `@alok1122`.

## Pet features

- Bold pixel-art robot faces: idle with blinking and gaze, happy, surprised, dizzy, angry (sloped brows), look left/right, wink, whistle, tickle, sleep, **DJ sunglasses**, **floating brows**. Focus glasses while the study timer runs.
- Touch gestures on the face screen (tap, double tap, hold, triple tap) and a Nokia-style menu: Study Timer, Stopwatch, Study Alarm, Mini-Tools (coin, dice, breathing), Battery & Sys. The menu works with the three touch soft keys or with the two buttons (Button 1 = back, Button 2 = next, Button 2 twice = open). Full table in `docs/BLE_API_SPEC.md` section 10.
- **1.1.0:** the clock is set automatically on connect, real battery percent (GPIO 2) with a sleepy low-battery face under 15 %, auto-sleep after 2 minutes with a dimmed screen and instant wake on touch or button, and a confetti animation plus phone vibration and notification when a study session ends.
- **1.2.0:** four home pages (eyes, desk clock, Pomodoro, notes viewer), gestures (double-tap Top = wink, hold Top = purr, Left+Right = tickle), boot logo and stored animation from LittleFS, notification banners (WhatsApp, Telegram, calls), night-sleep and morning-wake routine, exact battery voltage with deep sleep below 3.30 V.
- **1.3.0:** live telemetry every 2 s (battery volts and percent, chip temperature, CPU MHz, uptime, reset reason, heap, flash, LittleFS and its files, touch and button states with tap counters, OLED health, BLE signal, Wi-Fi, MAC) shown in the app's Device Monitor; remote Wi-Fi off, CPU 80/160 MHz, sleep/wake and restart.
- **1.4.0:** music mode: the phone's current song (Echo Music, Spotify, YouTube Music, any media app) shows on ECHO with a scrolling title and an 8-bar equalizer (simulated beat, not a real spectrum). NEXT on the pet leaves it, SELECT plays or pauses the phone.
- **1.5.0:** new PIN and hotspot password (see above) and a **touch mapper**: every gesture (Top, Left, Right x single / double / hold, and Left + Right together) runs an action you pick in the app, saved on the pet.
- Clock synced from the phone, popup messages from the app, live 128x64 drawing stream, BLE firmware update, Wi-Fi backup update.

## App tabs

- **Connect**: scan, passkey pairing, app-secret handshake, reconnect, forget pairing, log.
- **Control**: Touch mapper card, Music sync card (auto-sync, preview, send now, pause/resume, stop), Device Monitor (health strip, touch/button pills, RAM/flash/LittleFS meters, system card, quick power buttons; runs only while this tab is open and the pet is awake), status, 13 moods, Home/Menu, message popup, study timer, alarm, mute and key lock, display off/on, time sync.
- **Stream**: draw or stamp text on a 128x64 pad and see it live on the pet's OLED. Also:
  - **Live typing** toggle: every letter typed in the text box appears on the pet at once (wrapped and auto-sized).
  - **Play ZIP / animation.h**: pick a `.zip` (e.g. `KOLAVERI.zip`) or a `.h` with 1024-byte frames (128x64, row-major, MSB first). Play/Pause, FPS 10-25, frame scrubber, loop. Toggles for page-layout frames and invert if a file looks wrong. Hex (`0x..`) and binary (`0b..`) values are read, decimal tables are not.
  - **Play video (MP4)**: pick a video from the gallery, it is shrunk to fit 128x64, converted to 1 bit (Bayer dither or threshold) and streamed. Up to 3000 frames (200 s at 15 fps) are converted first, then it plays with the same controls. The phone screen stays on while converting and streaming.
  - **Pixel pad tools**: Clear, Invert, pen/eraser, **Preview** (shows the pad as the OLED will), **Send to Pet**, and a 64x32 "big cell" grid for easier finger drawing.
  - **Now playing**: shows the song from Echo Music, YouTube Music or any media app on the pet with DJ sunglasses, a scrolling title and artist, and animated bars (animated, not a real spectrum). Needs "Notification access" switched on once in Android settings. Keep the app open while it runs.
  Nothing is flashed, all of it goes over the live BLE stream. Real frame rate depends on the BLE link, a busy link drops frames instead of slowing the clip.
- **Storage**: flash and slot info, LittleFS files with delete, erase the old OTA slot. **Notes for the pet** (write or paste text, uploaded as `.txt`), **boot logo and animation** upload.
- **Stream** also has **Choose GIF / picture** (converted to 1-bit 128x64 and streamed).
- **Connect** has a background link switch (foreground service, auto reconnect). **Control** has the routine scheduler, notification mirroring with app filters, and live signal strength (dBm) and battery voltage in the status card.
- **Update**: BLE firmware upload (progress, CRC, resend on gaps) and Wi-Fi backup on/off.

## Build

GitHub Actions builds both parts on every push:

- `.github/workflows/build.yml`: debug APK, published as `Adi-Pet-test.apk` in the `test-build` release.
- `.github/workflows/build_firmware.yml`: `echo_firmware.bin` (OTA) and `echo_factory.bin` (first USB flash), published in the `firmware-build` release.

Locally: `gradle assembleDebug` (Android SDK 34, Gradle 8.9), `pio run -d esp32-firmware`.

## First run

1. Flash `echo_factory.bin` once over USB (`esptool.py --chip esp32c3 write_flash 0x0 echo_factory.bin`). Later updates go through the app's Update tab with `echo_firmware.bin`.
2. Install the APK, allow Bluetooth, tap **Scan**, tap `ECHO-BOT`, type the passkey `276403` in the system dialog.
3. The line under the title turns cyan and says "authed" when the handshake worked. Then use **Sync time from phone** once.

## Status

Not built or run on real hardware. The firmware was syntax-checked on a PC against stub headers and the NimBLE 1.4.3 signatures were verified against the real headers, but neither PlatformIO nor Gradle ran in the environment that wrote this. Expect small fixes after the first CI run and the first flash.

### New in 1.6.0
- **15 emotions** on the pet (`EMO:<NAME>`), one tap in the app, instant (text command only).
- **Connect faster**: the app scans for your remembered ECHO on launch, retries every 1.5-3 s, and a header pill shows Scanning / Connected / Reconnecting. The pet asks for a 7.5-15 ms connection interval.
- **GIF and Emoji tab**: cyan 128x64 live preview, 1-bit converted GIFs sent at 8-12 fps, progress bar, STOP and CLEAR, brightness slider.
- **Settings tab**: live touch (1, 2, 3) and button (B1, B2) dots, auto-connect switch, replay boot animation, pair or forget the device.
