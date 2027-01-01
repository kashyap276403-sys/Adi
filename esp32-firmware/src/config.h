#pragma once
#include <Arduino.h>
#include <time.h>

// ---------- Modular flags ----------
#define ENABLE_SOUND     0   // Phase-2 PWM buzzer on GPIO 10
#define ENABLE_VIBRATION 0   // Phase-2 vibration motor on GPIO 20
#define ENABLE_MIC       0   // Phase-2 I2S INMP441
#define BATTERY_MONITOR  1   // GPIO 2 via 100k/100k divider; 0 = not wired (reports "n/a")

#if ENABLE_MIC
#error "Mic not implemented: GPIO 2 is already BAT_ADC. Reassign pins before enabling."
#endif

// ---------- Pins ----------
#define PIN_SDA         6
#define PIN_SCL         7
#define PIN_TOUCH_TOP   3   // Top / head
#define PIN_TOUCH_LEFT  4
#define PIN_TOUCH_RIGHT 5
#define PIN_BTN_1       0
#define PIN_BTN_2       1
#define PIN_BAT_ADC     2
#define PIN_BUZZER      10
#define PIN_VIBRATION   20
#define PIN_MIC_SD      21

// ---------- Display ----------
#define SCREEN_W  128
#define SCREEN_H  64
#define OLED_ADDR 0x3C

// ---------- Battery (R_top = R_bottom, e.g. 100k/100k) ----------
#define BAT_DIVIDER_RATIO 2.0f
#define BAT_MIN_OTA_PCT   20
#define BAT_EMPTY_V       3.30f   // 0 %
#define BAT_CUTOFF_V      3.30f   // below this for BAT_CUTOFF_SAMPLES samples: deep sleep to protect the cell
#define BAT_CUTOFF_SAMPLES 20     // 20 x 500 ms = 10 s
#define BAT_FULL_V        4.20f   // 100 %
#define BAT_LOW_PCT       15      // sleepy face and warning below this
#define BAT_PRESENT_V     2.50f   // below this nothing is wired to GPIO 2: report "n/a"
#define BAT_RING          16      // moving average length (one sample every 500 ms)

// ---------- Timing (ms) ----------
#define TOUCH_IGNORE_BOOT_MS 1200UL
#define WDT_TIMEOUT_S        5
#define DEBOUNCE_MS          30UL
#define MULTICLICK_MS        350UL
#define TOUCH_LONG_MS        800UL
#define TOUCH_XLONG_MS       2500UL
#define TOUCH_HOLD_MS        2000UL   // "hold" gesture of the touch mapper
#define BTN1_LONG_MS         1500UL
#define BTN2_LONG_MS         2500UL
#define YAWN_AFTER_MS        90000UL
#define SLEEP_AFTER_MS       120000UL   // 2 min without touch, button or BLE command
#define OLED_CONTRAST_DIM    0x08
#define WIFI_IDLE_OFF_MS     600000UL

// ---------- Network ----------
#define BLE_NAME          "ECHO-BOT"
#define BLE_SERVICE_UUID  "4fafc201-1fb5-459e-8fcc-c5c9c331914b"
#define BLE_CHAR_UUID     "beb5483e-36e1-4688-b7f5-ea07361b26a8"
#define ECHO_PIN_CODE     "276403"
#define AP_SSID           "ECHO-BOT"
#define AP_PASS           "@alok1122"
#define OTA_KEY           "ECHO_OTA_2026"

// ---------- App link (BLE protocol, see docs/BLE_API_SPEC.md) ----------
#define APP_SVC_UUID      "a1d1c0de-0001-4e7b-9a30-5d3b0c9e1a00"
#define APP_CMD_UUID      "a1d1c0de-0002-4e7b-9a30-5d3b0c9e1a00"   // write + notify
#define APP_STAT_UUID     "a1d1c0de-0003-4e7b-9a30-5d3b0c9e1a00"   // read + notify
#define APP_STOR_UUID     "a1d1c0de-0004-4e7b-9a30-5d3b0c9e1a00"   // read (long)
#define APP_STRM_UUID     "a1d1c0de-0005-4e7b-9a30-5d3b0c9e1a00"   // write no response
#define APP_OCTL_UUID     "a1d1c0de-0006-4e7b-9a30-5d3b0c9e1a00"   // write + notify
#define APP_ODAT_UUID     "a1d1c0de-0007-4e7b-9a30-5d3b0c9e1a00"   // write no response
#define FW_VERSION        "1.6.0"
#define BLE_PASSKEY       276403UL          // pairing passkey, same as ECHO_PIN_CODE
#define APP_SECRET        ECHO_PIN_CODE     // app level AUTH:<secret>
#define BAT_MIN_WIFI_PCT  10
#define STREAM_TIMEOUT_MS 2000UL
// Identity tag: the OTA receivers reject any .bin that does not contain it.
static const char FW_ID_TAG[] __attribute__((used)) = "ECHO-OS-FW";

// Incremental search for FW_ID_TAG in a byte stream (works across chunk borders)
struct TagScan {
  uint8_t pos = 0;
  bool found = false;
};
static inline void tagFeed(TagScan& t, const uint8_t* d, size_t n) {
  const size_t L = sizeof(FW_ID_TAG) - 1;
  for (size_t i = 0; i < n && !t.found; i++) {
    uint8_t c = d[i];
    if (c == (uint8_t)FW_ID_TAG[t.pos]) {
      if (++t.pos == L) t.found = true;
    } else {
      t.pos = (c == (uint8_t)FW_ID_TAG[0]) ? 1 : 0;
    }
  }
}

// ---------- Shared state ----------
enum Mood : uint8_t {
  MOOD_IDLE, MOOD_HAPPY, MOOD_SURPRISED, MOOD_DIZZY, MOOD_ANGRY, MOOD_LOOK_LEFT,
  MOOD_LOOK_RIGHT, MOOD_WINK, MOOD_WHISTLE, MOOD_TICKLE, MOOD_SLEEP, MOOD_DJ, MOOD_BROW,
  // firmware 1.6.0: the 15 emotions, selected with EMO:<NAME> (faces come from emotions.h)
  MOOD_E_ANGRY, MOOD_E_FRUSTRATED, MOOD_E_UNIMPRESSED, MOOD_E_SLEEPY, MOOD_E_SUSPICIOUS, MOOD_E_SQUINT, MOOD_E_FURIOUS, MOOD_E_FOCUSED, MOOD_E_ANNOYED, MOOD_E_SKEPTIC, MOOD_E_SAD, MOOD_E_WORRIED, MOOD_E_SCARED, MOOD_E_GLEE, MOOD_E_HAPPY,
  MOOD_COUNT
};

static const char* const MOOD_NAMES[MOOD_COUNT] = {
  "IDLE", "HAPPY", "SURPRISED", "DIZZY", "ANGRY", "LOOK_LEFT",
  "LOOK_RIGHT", "WINK", "WHISTLE", "TICKLE", "SLEEP", "DJ", "BROW",
  "E_ANGRY", "E_FRUSTRATED", "E_UNIMPRESSED", "E_SLEEPY", "E_SUSPICIOUS", "E_SQUINT", "E_FURIOUS", "E_FOCUSED", "E_ANNOYED", "E_SKEPTIC", "E_SAD", "E_WORRIED", "E_SCARED", "E_GLEE", "E_HAPPY"
};

enum WifiRequest : uint8_t { WIFI_REQ_NONE, WIFI_REQ_ON, WIFI_REQ_OFF };

struct EchoState {
  // Face
  Mood mood = MOOD_IDLE;
  uint8_t userContrast = 0xCF;        // BRIGHT:<5-100> from the app (not saved, the app sends it again on every connect)
  volatile bool bootReplay = false;   // BOOT command: main loop plays the boot animation once
  uint32_t moodUntil = 0;
  uint32_t lastActivity = 0;
  char popup[64] = "";
  uint32_t popupUntil = 0;
  // Flags
  bool mute = false;
  bool keyLock = false;
  // Study timer
  uint32_t timerPresetMs = 25UL * 60000UL;
  uint32_t timerLeftMs = 25UL * 60000UL;
  uint32_t timerTick = 0;
  bool timerRunning = false;
  // Stopwatch
  uint32_t swAccumMs = 0;
  uint32_t swStart = 0;
  bool swRunning = false;
  // Alarm (countdown)
  bool alarmSet = false;
  bool alarmRinging = false;
  uint32_t alarmStart = 0;
  uint32_t alarmDurationMs = 0;
  // Battery
  float voltage = 0.0f;
  int batteryPct = -1;                  // -1 = unknown (no battery wired)
  bool lowBatt = false;                 // below BAT_LOW_PCT (with hysteresis)
  // Radio
  bool wifiOn = false;
  volatile WifiRequest wifiReq = WIFI_REQ_NONE;
  // App link
  volatile bool streaming = false;      // live frame stream owns the display
  volatile bool streamStopReq = false;  // set by the on-device Back key
  volatile bool bleOta = false;         // BLE firmware transfer running
  bool screenOff = false;               // SLEEP:1 from the app
  bool clockSet = false;
  uint32_t clockEpoch = 0;              // unix seconds at clockMs
  uint32_t clockMs = 0;
  int16_t clockTz = 0;                  // minutes east of UTC
  // Study timer finished
  uint16_t timerDoneMin = 0;            // minutes of the finished session, consumed by protoLoop (EVT:TIMER_DONE)
  uint32_t celebrateUntil = 0;          // OLED celebration window
  // 1.2.0
  uint8_t homePage = 0;                 // 0 eyes, 1 clock, 2 pomodoro, 3 notes
  uint32_t pageShownAt = 0;
  bool use24h = true;
  bool bleLink = false;                 // a phone is connected (clock page icon)
  bool battCutoff = false;              // battery under BAT_CUTOFF_V long enough: deep sleep
  int16_t schedSleepMin = -1;           // minute of day for the night sleep, -1 = off
  int16_t schedWakeMin = -1;            // minute of day for the morning wake-up, -1 = off
  bool notesDirty = true;               // file list changed, reload notes
  uint8_t animReq = 0;                  // 1 = start stored animation, 2 = stop (serviced in main loop)
  uint8_t animFps = 10;
  bool animActive = false;              // a stored animation is playing
  char notifTitle[24] = "";             // banner from the phone: app icon id + sender
  char notifIcon = 'N';
  uint32_t notifUntil = 0;
  // 1.3.0
  bool dimmed = false;                  // OLED contrast lowered (sleeping face)
  uint32_t restartAt = 0;               // RESTART command: millis() deadline, 0 = none
};

static EchoState G;

// HH:MM or HH:MM:SS from the phone-synced clock; "--:--" until TIME: arrives
static inline void formatClock(char* out, size_t cap, bool seconds) {
  if (!G.clockSet) {
    snprintf(out, cap, seconds ? "--:--:--" : "--:--");
    return;
  }
  time_t t = (time_t)(G.clockEpoch + (millis() - G.clockMs) / 1000UL) + (time_t)G.clockTz * 60;
  struct tm tmv;
  gmtime_r(&t, &tmv);
  if (seconds) snprintf(out, cap, "%02d:%02d:%02d", tmv.tm_hour, tmv.tm_min, tmv.tm_sec);
  else snprintf(out, cap, "%02d:%02d", tmv.tm_hour, tmv.tm_min);
}

// Local date and time from the synced clock. Returns false until TIME: arrived.
struct LocalTime { int h, m, s, wday, day, mon, year; uint32_t dayNo; };
static inline bool localTime(LocalTime& o) {
  if (!G.clockSet) return false;
  time_t t = (time_t)(G.clockEpoch + (millis() - G.clockMs) / 1000UL) + (time_t)G.clockTz * 60;
  struct tm tmv;
  gmtime_r(&t, &tmv);
  o.h = tmv.tm_hour; o.m = tmv.tm_min; o.s = tmv.tm_sec; o.wday = tmv.tm_wday;
  o.day = tmv.tm_mday; o.mon = tmv.tm_mon; o.year = tmv.tm_year + 1900;
  o.dayNo = (uint32_t)(t / 86400);
  return true;
}

static inline void setMood(Mood m, uint32_t durationMs) {
  G.mood = m;
  G.moodUntil = millis() + durationMs;
}

static inline void showPopup(const char* text, uint32_t durationMs = 2000) {
  strncpy(G.popup, text, sizeof(G.popup) - 1);
  G.popup[sizeof(G.popup) - 1] = '\0';
  G.popupUntil = millis() + durationMs;
}

static inline void wakeUp() {
  G.lastActivity = millis();
  if (G.mood == MOOD_SLEEP) {   // woken from sleep: quick surprised blink, then back to idle
    G.mood = MOOD_SURPRISED;
    G.moodUntil = millis() + 1100;
  }
}

// ---------- Phase-2 feedback hooks (no-ops while disabled) ----------
static uint32_t fxSoundUntil = 0;
static uint32_t fxVibeUntil = 0;

static inline void fxBegin() {
#if ENABLE_SOUND
  ledcSetup(0, 2000, 10);
  ledcAttachPin(PIN_BUZZER, 0);
#endif
#if ENABLE_VIBRATION
  pinMode(PIN_VIBRATION, OUTPUT);
  digitalWrite(PIN_VIBRATION, LOW);
#endif
}

static inline void fxNotify(uint32_t ms = 80) {
  if (G.mute) return;
#if ENABLE_SOUND
  ledcWriteTone(0, 2000);
  fxSoundUntil = millis() + ms;
#endif
#if ENABLE_VIBRATION
  digitalWrite(PIN_VIBRATION, HIGH);
  fxVibeUntil = millis() + ms;
#endif
  (void)ms;
}

static inline void fxUpdate() {
#if ENABLE_SOUND
  if (fxSoundUntil && (int32_t)(millis() - fxSoundUntil) >= 0) {
    ledcWriteTone(0, 0);
    fxSoundUntil = 0;
  }
#endif
#if ENABLE_VIBRATION
  if (fxVibeUntil && (int32_t)(millis() - fxVibeUntil) >= 0) {
    digitalWrite(PIN_VIBRATION, LOW);
    fxVibeUntil = 0;
  }
#endif
}
