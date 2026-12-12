# ADI Pet

Android app and ESP32 firmware for the **2-in-1 Desk Pet + Keyring** gadget.

| Folder | What |
|---|---|
| `app/` | Android app (Kotlin, no UI library, minSdk 29). Controls the pet over BLE |
| `firmware/AdiDeskPet/` | ESP32 Arduino sketch, open `AdiDeskPet.ino` |
| `firmware/BLE_API_SPEC.md` | UUIDs, commands, JSON, stream and OTA protocol |

## App features

- **Connect**: scan, pair (6-digit passkey), app-secret handshake, reconnect, forget pairing, log.
- **Control**: status, mood, PET/KEY/MENU mode, badge text, screen off/wake, clock sync.
- **Stream**: draw or stamp text on a 128x64 pad and see it live on the pet's OLED.
- **Storage**: flash and slot info, LittleFS files with delete, erase the old OTA slot.
- **Update**: firmware update over BLE (progress, CRC, resend on gaps) and on-demand Wi-Fi for the Wi-Fi update page.

## Build

GitHub Actions builds the debug APK on every push (`.github/workflows/build.yml`), the APK is attached to the `test-build` release.
Locally with Android SDK 34 and Gradle 8.9: `gradle assembleDebug`, tests: `gradle testDebugUnitTest`.

## First run

1. Flash the firmware (see the header of `AdiDeskPet.ino`), set the same `APP_SECRET` in the app's Connect tab.
2. Install the APK, allow Bluetooth permission, tap **Scan**, tap the pet, type the passkey (default `123456`, change it in the firmware).
3. The top bar turns blue and says "connected" when the handshake worked.

Not yet tested on real hardware.
