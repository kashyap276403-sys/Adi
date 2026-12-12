/*****************************************************************************
 *  ADI  Desk Pet + Keyring   -   master firmware   (ESP32, Arduino core)
 *  ---------------------------------------------------------------------------
 *  Hardware : ESP32 DevKit, SSD1306 128x64 I2C OLED, 3x TTP223 touch,
 *             2x push button, 3.7 V Li-ion + TP4056 (Type-C).
 *  Control  : custom Android app over BLE (see BLE_API_SPEC.md).
 *
 *  ARDUINO IDE SETTINGS
 *    Board            : "ESP32 Dev Module"  (arduino-esp32 core 2.0.x or 3.x)
 *    Partition Scheme : "Minimal SPIFFS (1.9MB APP with OTA / 190KB SPIFFS)"
 *                       -> 2 x 1.9 MB OTA app slots (app0/app1) + LittleFS.
 *                       (or use the partitions.csv shipped next to this sketch)
 *    Flash size 4MB, CPU 240 MHz (firmware drops itself to 80 MHz on screen-off)
 *    Libraries        : "Adafruit GFX Library", "Adafruit SSD1306"
 *                       (everything else ships with the ESP32 core)
 *
 *  SECURITY - CHANGE BEFORE SHIPPING
 *    BLE_PASSKEY  : 6-digit static passkey typed on the phone while pairing.
 *    APP_SECRET   : application-level secret sent by the app with AUTH:<secret>.
 *                   Also the HTTP Basic-Auth password (user "adi") of Wi-Fi OTA.
 *
 *  RESERVED FUTURE PINS (keep free in the base wiring)
 *    I2S shared clocks : BCLK=18  WS/LRCK=19
 *    MAX98357A DIN     : GPIO23  (I2S data out -> speaker, cap volume 50-60 %)
 *    INMP441  SD       : GPIO34  (I2S data in, input-only pin)
 *
 *  OPTIONAL ADDED PIN
 *    GPIO35 (ADC1) = battery sense through a 100k/100k divider on BAT+.
 *    Without the divider set BATT_SENSE_ENABLED to 0.
 *
 *  NOT TESTED ON REAL HARDWARE - bring-up checklist is in BLE_API_SPEC.md.
 *****************************************************************************/

#define SSD1306_NO_SPLASH
#include <Arduino.h>
#include <Wire.h>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>
#include <Preferences.h>
#include <LittleFS.h>
#include <WiFi.h>
#include <WebServer.h>
#include <Update.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>
#include <BLESecurity.h>
#include <esp_ota_ops.h>
#include <esp_partition.h>
#include <esp_task_wdt.h>
#include <esp_system.h>
#include <stdarg.h>
#include <time.h>
#include <math.h>
#if __has_include(<esp_arduino_version.h>)
#include <esp_arduino_version.h>
#endif
#ifndef ESP_ARDUINO_VERSION_MAJOR
#define ESP_ARDUINO_VERSION_MAJOR 2
#endif

#ifndef ARDUINO_ARCH_ESP32
#error "This firmware targets the ESP32 Arduino core."
#endif

// ============================================================================
// 1. CONFIGURATION
// ============================================================================
static const char FW_VERSION[] = "1.0.0";
// Identity tag. Every valid firmware image must contain this string; the OTA
// receiver scans the incoming stream for it, so a foreign .bin is rejected.
static const char FW_ID_TAG[] __attribute__((used)) = "ADI-DESKPET-FW";
#define FW_TAG_LEN       (sizeof(FW_ID_TAG) - 1)
#define OTA_PROTO_VER    1
#define OTA_ALLOW_DOWNGRADE   0     // 1 = accept an older declared version
#define OTA_CHECK_PROJECT     0     // 1 = also require same sketch/project name

// ---- security (CHANGE THESE) ----
#define BLE_PASSKEY      123456UL
static const char APP_SECRET[] = "adi-pet-2026";
#define AUTH_MAX_FAILS   3
#define AUTH_LOCKOUT_MS  30000UL

// ---- pins ----
static const uint8_t PIN_SDA = 21, PIN_SCL = 22;
static const uint8_t PIN_TOUCH_HEAD = 32, PIN_TOUCH_LEFT = 33, PIN_TOUCH_RIGHT = 25;
static const uint8_t PIN_BTN1 = 26;          // Mode / Back
static const uint8_t PIN_BTN2 = 27;          // Sleep / Wake
static const uint8_t PIN_BATT = 35;          // optional battery sense (ADC1_CH7)
// reserved for the future voice add-on (not used by this firmware)
static const uint8_t PIN_I2S_BCLK = 18, PIN_I2S_WS = 19, PIN_I2S_DOUT = 23, PIN_I2S_DIN = 34;

#define BATT_SENSE_ENABLED   1
#define BATT_DIVIDER_RATIO   2.0f
#define BATT_MIN_RADIO_MV    3600       // below: Wi-Fi ON refused
#define BATT_MIN_OTA_MV      3700       // below: any OTA / clean refused
#define BATT_ABORT_MV        3400       // OTA aborted if below for BATT_ABORT_MS
#define BATT_ABORT_MS        3000UL
#define BATT_REQUIRE_SENSE_FOR_OTA 0    // 1 = refuse OTA when no divider fitted

// ---- display ----
static const uint8_t  OLED_ADDR = 0x3C;
static const uint16_t SCR_W = 128, SCR_H = 64;
#define FRAME_BYTES      1024           // 128*64/8

// ---- input timing ----
#define FILTER_MS          25           // electrical debounce
#define TOUCH_LOCKOUT_MS   220          // pocket-safe: min gap between taps
#define BTN_LOCKOUT_MS     250
#define STUCK_MS           5000         // contact longer than this = pocket, ignored
#define TRIPLE_WINDOW_MS   600
#define RIGHT_LONG_MS      800
#define BTN1_LONG_MS       600
#define COMBO_RESTART_MS   2000

// ---- behaviour timing ----
#define MENU_IDLE_MS        10000UL
#define PET_IDLE_SLEEP_MS   45000UL
#define TEMP_MOOD_MS        2500UL
#define SCREEN_AUTO_OFF_MS  0UL         // 0 = disabled
#define STREAM_TIMEOUT_MS   2000UL
#define OTA_RX_TIMEOUT_MS   10000UL
#define WIFI_CONNECT_TIMEOUT_MS 20000UL
#define WIFI_IDLE_OFF_MS    180000UL
#define STATUS_PERIOD_MS    5000UL
#define HEALTH_CONFIRM_MS   15000UL
#define UI_FRAME_PET_MS     50
#define UI_FRAME_OTHER_MS   100

// ============================================================================
// 2. BLE IDENTIFIERS (must match the Android app)
// ============================================================================
#define SVC_UUID       "a1d1c0de-0001-4e7b-9a30-5d3b0c9e1a00"
#define CHR_CMD_UUID   "a1d1c0de-0002-4e7b-9a30-5d3b0c9e1a00"   // write + notify
#define CHR_STAT_UUID  "a1d1c0de-0003-4e7b-9a30-5d3b0c9e1a00"   // read + notify
#define CHR_STOR_UUID  "a1d1c0de-0004-4e7b-9a30-5d3b0c9e1a00"   // read (long)
#define CHR_STRM_UUID  "a1d1c0de-0005-4e7b-9a30-5d3b0c9e1a00"   // write no response
#define CHR_OCTL_UUID  "a1d1c0de-0006-4e7b-9a30-5d3b0c9e1a00"   // write + notify
#define CHR_ODAT_UUID  "a1d1c0de-0007-4e7b-9a30-5d3b0c9e1a00"   // write no response

#define BLE_MTU_WANTED   247
#define CMD_MAX          128
#define CMDQ_N           8
#define STREAM_HDR       4
#define OTA_MAX_PKT      244            // ATT payload at MTU 247
#define OTA_RING_SLOTS   24
#define OTA_ACK_EVERY    8
#define OTA_WINDOW       16
#define OTA_HDR_BYTES    128
#define OTA_MIN_SIZE     65536UL

// ============================================================================
// 3. TYPES + GLOBAL STATE
// ============================================================================
enum Mood : uint8_t { M_NEUTRAL, M_HAPPY, M_SHY, M_ANGRY, M_SAD, M_LOVE, M_SURPRISED, M_SLEEP, M_COUNT };
static const char* const MOOD_NAMES[M_COUNT] = { "NEUTRAL", "HAPPY", "SHY", "ANGRY", "SAD", "LOVE", "SURPRISED", "SLEEP" };
enum Mode : uint8_t { MODE_PET, MODE_KEY, MODE_MENU, MODE_TOOL };
static const char* const MODE_NAMES[4] = { "PET", "KEY", "MENU", "TOOL" };
enum Tool : uint8_t { TOOL_STOPWATCH, TOOL_TIMER, TOOL_POMODORO, TOOL_COIN, TOOL_COUNT };
static const char* const TOOL_NAMES[TOOL_COUNT] = { "Stopwatch", "Timer", "Pomodoro", "Coin Toss" };
enum Ev : uint8_t { EV_NONE, EV_HEAD, EV_LEFT, EV_LEFT3, EV_RIGHT, EV_RIGHT_LONG, EV_B1_CLICK, EV_B1_LONG, EV_B2_CLICK };

// OTA error codes (also used in OTA_CTRL notifications)
enum OtaErr : uint8_t {
  OE_NONE = 0, OE_BATT = 1, OE_STREAM = 2, OE_BAD_HDR = 3, OE_SIZE = 4, OE_BUSY = 5,
  OE_AUTH = 6, OE_FLASH = 7, OE_CRC = 8, OE_TIMEOUT = 9, OE_WIFI = 10, OE_VERSION = 11,
  OE_TAG = 12, OE_OVERFLOW = 13, OE_INCOMPLETE = 14, OE_BAD_CMD = 15, OE_BATT_DROP = 16
};

static Adafruit_SSD1306 display(SCR_W, SCR_H, &Wire, -1, 400000UL, 400000UL);
static Preferences prefs;
static WebServer http(80);
static portMUX_TYPE mux = portMUX_INITIALIZER_UNLOCKED;

static bool displayOk = false, fsOk = false, screenOn = true, dirty = true;
static Mode mode = MODE_PET, baseMode = MODE_PET;
static Tool tool = TOOL_STOPWATCH;
static Mood baseMood = M_NEUTRAL, tempMood = M_NEUTRAL;
static uint32_t tempMoodUntil = 0, lastActivity = 0, lastRender = 0, screenOffAt = 0;
static bool petAsleep = false;
static uint8_t menuIdx = 0, keyCard = 0, badgeStyle = 0;
static char badgeText[13] = "ADI";
static char toastMsg[22] = "";
static uint32_t toastUntil = 0;
static bool alertActive = false;
static char alertMsg[16] = "";
static uint32_t alertUntil = 0;
static uint32_t rebootAt = 0;
enum WifiState : uint8_t { WF_OFF, WF_CONNECTING, WF_ON };
static WifiState wifiState = WF_OFF;
static volatile bool streamActive = false;

// clock (software, set by TIME: command)
static bool clockSet = false;
static uint32_t clkEpoch = 0, clkMs = 0;
static int16_t clkTz = 0;

// battery
static bool battKnown = false, brownoutLatched = false;
static uint32_t battMv = 0;
static int8_t battPct = -1;
static uint32_t battLowSince = 0;

// BLE link state (written from BLE task, read from loop)
static BLEServer* bleServer = nullptr;
static BLECharacteristic *chCmd, *chStat, *chStor, *chStrm, *chOctl, *chOdat;
static volatile bool bleConnected = false, authed = false, bleEvtConn = false, bleEvtDisc = false;
static volatile uint16_t bleMtu = 23, bleConnId = 0;
static uint8_t authFails = 0;
static uint32_t authLockUntil = 0;
static bool statusDirty = false;
static uint32_t lastStatusAt = 0;

// ============================================================================
// 4. SMALL HELPERS
// ============================================================================
static inline bool reached(uint32_t now, uint32_t t) { return (int32_t)(now - t) >= 0; }
static inline uint32_t rd32(const uint8_t* p) { return p[0] | (p[1] << 8) | (p[2] << 16) | ((uint32_t)p[3] << 24); }
static inline uint16_t rd16(const uint8_t* p) { return p[0] | (p[1] << 8); }

static bool startsCI(const char* s, const char* p) { return strncasecmp(s, p, strlen(p)) == 0; }
static bool eqCI(const char* s, const char* p) { return strcasecmp(s, p) == 0; }
static bool ctEq(const char* a, const char* b) {            // constant-time compare
  size_t la = strlen(a), lb = strlen(b);
  uint8_t d = (la != lb);
  for (size_t i = 0; i < lb; i++) d |= (uint8_t)((i < la ? a[i] : 0) ^ b[i]);
  return d == 0;
}

static uint32_t crc32Update(uint32_t crc, const uint8_t* d, size_t n) {   // zlib compatible
  static const uint32_t tab[16] = {
    0x00000000, 0x1DB71064, 0x3B6E20C8, 0x26D930AC, 0x76DC4190, 0x6B6B51F4, 0x4DB26158, 0x5005713C,
    0xEDB88320, 0xF00F9344, 0xD6D6A3E8, 0xCB61B38C, 0x9B64C2B0, 0x86D3D2D4, 0xA00AE278, 0xBDBDF21C };
  for (size_t i = 0; i < n; i++) {
    crc ^= d[i];
    crc = (crc >> 4) ^ tab[crc & 0x0F];
    crc = (crc >> 4) ^ tab[crc & 0x0F];
  }
  return crc;
}

struct JBuf {                                   // bounded snprintf appender
  char* b; size_t cap; size_t n; bool over;
  void add(const char* fmt, ...) {
    if (over) return;
    va_list ap; va_start(ap, fmt);
    int r = vsnprintf(b + n, cap - n, fmt, ap);
    va_end(ap);
    if (r < 0 || (size_t)r >= cap - n) { over = true; b[n] = 0; } else n += (size_t)r;
  }
  void str(const char* s) {                     // JSON string literal with escaping
    add("\"");
    for (; *s; s++) {
      unsigned char c = (unsigned char)*s;
      if (c == '"' || c == '\\') add("\\%c", c);
      else if (c < 0x20 || c > 0x7E) add("?");
      else add("%c", c);
    }
    add("\"");
  }
};

static void sanitizeText(char* dst, size_t cap, const char* src) {   // printable ASCII, no quotes
  size_t o = 0;
  for (; *src && o + 1 < cap; src++) {
    char c = *src;
    if (c == '"' || c == '\\' || (uint8_t)c < 0x20 || (uint8_t)c > 0x7E) c = '?';
    dst[o++] = c;
  }
  dst[o] = 0;
  while (o > 0 && dst[o - 1] == ' ') dst[--o] = 0;    // trim right
}

static void toast(const char* msg, uint32_t ms = 1500) {
  strlcpy(toastMsg, msg, sizeof(toastMsg));
  toastUntil = millis() + ms; dirty = true;
}
static void markActivity(uint32_t now) { lastActivity = now; petAsleep = false; dirty = true; }

// ============================================================================
// 5. BATTERY + POWER GUARDS
// ============================================================================
static int8_t battPercentFromMv(uint32_t mv) {
  static const uint16_t lut[][2] = { {3300,0},{3500,5},{3600,12},{3700,25},{3750,35},{3800,48},
                                     {3850,58},{3900,66},{3950,75},{4000,83},{4100,93},{4200,100} };
  if (mv <= lut[0][0]) return 0;
  for (uint8_t i = 1; i < sizeof(lut) / sizeof(lut[0]); i++) {
    if (mv <= lut[i][0]) {
      uint32_t span = lut[i][0] - lut[i - 1][0];
      return (int8_t)(lut[i - 1][1] + (uint32_t)(mv - lut[i - 1][0]) * (lut[i][1] - lut[i - 1][1]) / span);
    }
  }
  return 100;
}

static void battSample(uint32_t now) {
#if BATT_SENSE_ENABLED
  static uint32_t last = 0;
  if (last && now - last < 2000) return;
  last = now;
  uint32_t acc = 0;
  for (int i = 0; i < 8; i++) acc += analogReadMilliVolts(PIN_BATT);
  uint32_t mv = (uint32_t)((acc / 8) * BATT_DIVIDER_RATIO);
  if (mv < 2500 || mv > 4500) { battKnown = false; battMv = 0; battPct = -1; return; }  // not fitted / floating
  battMv = battKnown ? (battMv * 3 + mv) / 4 : mv;
  battKnown = true;
  battPct = battPercentFromMv(battMv);
  if (brownoutLatched && battMv >= 3900) brownoutLatched = false;
#else
  (void)now;
#endif
}
static bool battAllowRadio() { return !brownoutLatched && (!battKnown || battMv >= BATT_MIN_RADIO_MV); }
static bool battAllowOta() {
  if (brownoutLatched) return false;
  if (!battKnown) return !BATT_REQUIRE_SENSE_FOR_OTA;
  return battMv >= BATT_MIN_OTA_MV;
}

// ============================================================================
// 6. OLED: init, recovery, helpers
// ============================================================================
static void i2cRecover() {
  Wire.end();
  pinMode(PIN_SDA, INPUT_PULLUP);
  pinMode(PIN_SCL, OUTPUT);
  digitalWrite(PIN_SCL, HIGH);
  delayMicroseconds(5);
  if (digitalRead(PIN_SDA) == LOW) {            // a slave is holding SDA: clock it out
    for (int i = 0; i < 9; i++) {
      digitalWrite(PIN_SCL, LOW);  delayMicroseconds(5);
      digitalWrite(PIN_SCL, HIGH); delayMicroseconds(5);
      if (digitalRead(PIN_SDA) == HIGH) break;
    }
  }
  pinMode(PIN_SDA, OUTPUT);                     // generate a STOP condition
  digitalWrite(PIN_SDA, LOW);  delayMicroseconds(5);
  digitalWrite(PIN_SCL, HIGH); delayMicroseconds(5);
  digitalWrite(PIN_SDA, HIGH); delayMicroseconds(5);
  Wire.begin(PIN_SDA, PIN_SCL);
  Wire.setClock(400000UL);
}

static bool oledInit() {
  displayOk = display.begin(SSD1306_SWITCHCAPVCC, OLED_ADDR, false, false);
  if (displayOk) { display.clearDisplay(); display.setTextWrap(false); display.display(); }
  dirty = true;
  return displayOk;
}

static bool oledProbe() {
  Wire.beginTransmission(OLED_ADDR);
  return Wire.endTransmission() == 0;
}

static void oledHealth(uint32_t now) {          // bus recovery / re-init fallback
  static uint32_t next = 0;
  static uint8_t fails = 0;
  if (!reached(now, next)) return;
  next = now + (displayOk ? 3000UL : 5000UL);
  if (oledProbe()) {
    fails = 0;
    if (!displayOk) oledInit();
    return;
  }
  if (++fails >= 2) {
    fails = 0;
    i2cRecover();
    if (oledProbe()) oledInit(); else displayOk = false;
  }
}

static void screenSet(bool on) {
  if (on == screenOn) return;
  screenOn = on;
  if (on) {
    setCpuFrequencyMhz(240);
    oledInit();                                 // re-init also re-enables the charge pump
    markActivity(millis());
  } else {
    if (displayOk) display.ssd1306_command(SSD1306_DISPLAYOFF);
    screenOffAt = millis();
    if (wifiState == WF_OFF && !streamActive) setCpuFrequencyMhz(80);   // BLE still runs at 80 MHz
  }
  statusDirty = true;
}

// forward declarations (BLE side is defined further down)
static void bleSend(BLECharacteristic* c, const uint8_t* d, size_t n);
static void sendResp(const char* s);
static void wifiStop(const char* why);

// ============================================================================
// 7. TOOLS  (Stopwatch, Timer, Pomodoro, Coin Toss) - all keep running in the
//    background when you leave the tool screen.
// ============================================================================
struct Countdown { bool running; uint32_t t0; uint32_t remain; uint32_t total; };
static uint32_t cdRemain(const Countdown& c, uint32_t now) {
  if (!c.running) return c.remain;
  uint32_t el = now - c.t0;
  return el >= c.remain ? 0 : c.remain - el;
}
static void cdStart(Countdown& c, uint32_t now) { if (c.remain == 0) c.remain = c.total; c.t0 = now; c.running = true; }
static void cdPause(Countdown& c, uint32_t now) { c.remain = cdRemain(c, now); c.running = false; }
static void cdReset(Countdown& c, uint32_t total) { c.running = false; c.total = total; c.remain = total; }

static struct { bool running; uint32_t t0, accum, lap; } sw = { false, 0, 0, 0 };
static Countdown tmr = { false, 0, 5UL * 60000UL, 5UL * 60000UL };
static uint8_t tmrPresetMin = 5;
static Countdown pomo = { false, 0, 25UL * 60000UL, 25UL * 60000UL };
static bool pomoFocus = true;
static uint8_t pomoCycles = 0;
static struct { bool tossing; uint32_t t0, t1; bool heads; bool have; uint16_t nH, nT; } coin = { false, 0, 0, true, false, 0, 0 };
static uint32_t coinOverlayUntil = 0;

static uint32_t swElapsed(uint32_t now) { return sw.accum + (sw.running ? now - sw.t0 : 0); }
static void swToggle(uint32_t now) {
  if (sw.running) { sw.accum += now - sw.t0; sw.running = false; } else { sw.t0 = now; sw.running = true; }
}
static void swReset() { sw.running = false; sw.accum = 0; sw.lap = 0; }
static void coinToss(uint32_t now) {
  if (coin.tossing) return;
  coin.tossing = true; coin.t0 = now; coin.t1 = now + 1200; coin.heads = (esp_random() & 1) != 0;
}
static void raiseAlert(const char* msg, uint32_t now) {
  strlcpy(alertMsg, msg, sizeof(alertMsg));
  alertActive = true; alertUntil = now + 4000; dirty = true;
}
static void toolsTick(uint32_t now) {
  if (tmr.running && cdRemain(tmr, now) == 0) { tmr.running = false; tmr.remain = 0; raiseAlert("TIME UP!", now); }
  if (pomo.running && cdRemain(pomo, now) == 0) {
    if (pomoFocus) { pomoCycles++; pomoFocus = false; cdReset(pomo, 5UL * 60000UL);  raiseAlert("BREAK!", now); }
    else           { pomoFocus = true;                cdReset(pomo, 25UL * 60000UL); raiseAlert("FOCUS!", now); }
    cdStart(pomo, now);
  }
  if (coin.tossing && reached(now, coin.t1)) {
    coin.tossing = false; coin.have = true;
    if (coin.heads) coin.nH++; else coin.nT++;
    dirty = true;
  }
}
static void toolEvent(Ev e, uint32_t now) {
  switch (tool) {
    case TOOL_STOPWATCH:
      if (e == EV_HEAD) swToggle(now);
      else if (e == EV_LEFT && sw.running) sw.lap = swElapsed(now);       // lap marker
      else if (e == EV_RIGHT_LONG) swReset();
      break;
    case TOOL_TIMER:
      if (e == EV_HEAD) { if (tmr.running) cdPause(tmr, now); else cdStart(tmr, now); }
      else if (e == EV_LEFT && !tmr.running) {                            // preset 5m <-> 10m
        tmrPresetMin = (tmrPresetMin == 5) ? 10 : 5;
        cdReset(tmr, tmrPresetMin * 60000UL);
      } else if (e == EV_RIGHT_LONG) cdReset(tmr, tmrPresetMin * 60000UL);
      break;
    case TOOL_POMODORO:
      if (e == EV_HEAD) { if (pomo.running) cdPause(pomo, now); else cdStart(pomo, now); }
      else if (e == EV_LEFT && !pomo.running) {                           // skip to the other phase
        pomoFocus = !pomoFocus; cdReset(pomo, pomoFocus ? 25UL * 60000UL : 5UL * 60000UL);
      } else if (e == EV_RIGHT_LONG) { pomoFocus = true; pomoCycles = 0; cdReset(pomo, 25UL * 60000UL); }
      break;
    case TOOL_COIN:
      if (e == EV_HEAD) coinToss(now);
      else if (e == EV_RIGHT_LONG) { coin.nH = coin.nT = 0; coin.have = false; coin.tossing = false; }
      break;
    default: break;
  }
  dirty = true;
}

// ============================================================================
// 8. LIVE FRAME STREAM  (128x64 mono, 1024 B, native SSD1306 page layout)
// ============================================================================
static uint8_t asmBuf[FRAME_BYTES], showBuf[FRAME_BYTES];
static volatile bool frameReady = false;
static bool asmActive = false, haveLastSeq = false;
static uint16_t asmFill = 0;
static uint8_t asmSeq = 0, lastSeq = 0;
static volatile uint32_t streamLastFrameAt = 0;
static uint32_t streamFrames = 0, streamDrops = 0;

static void streamStart(uint32_t now) {
  asmActive = false; asmFill = 0; haveLastSeq = false; frameReady = false;
  streamFrames = 0; streamDrops = 0; streamLastFrameAt = now;
  streamActive = true; statusDirty = true;
}
static void streamStop(const char* why) {
  if (!streamActive) return;
  streamActive = false; asmActive = false; frameReady = false;
  char b[40]; snprintf(b, sizeof(b), "EVT:STREAM_STOP:%s", why);
  sendResp(b);
  dirty = true; statusDirty = true;
}
static void streamPump(uint32_t now) {
  if (!streamActive) return;
  if (frameReady) {
    portENTER_CRITICAL(&mux);
    if (displayOk && screenOn) memcpy(display.getBuffer(), showBuf, FRAME_BYTES);
    frameReady = false;
    portEXIT_CRITICAL(&mux);
    if (displayOk && screenOn) display.display();
  }
  if (now - streamLastFrameAt > STREAM_TIMEOUT_MS) streamStop("TIMEOUT");   // fall back to offline UI
}

// ============================================================================
// 9. OTA CORE  (BLE OTA + Wi-Fi OTA share the image checker)
// ============================================================================
enum OtaState : uint8_t { OTA_IDLE, OTA_RX };
struct ImgCheck { uint8_t hdr[OTA_HDR_BYTES]; uint16_t fill; bool hdrOk; uint8_t tagPos; bool tagFound; };
static ImgCheck img;
static OtaState otaState = OTA_IDLE;
static uint32_t otaTotal = 0, otaCrcExp = 0, otaCrcRun = 0, otaWritten = 0, otaLastRx = 0, otaLastAck = 0;
static uint16_t otaExpSeq = 0, otaPktsSinceAck = 0, otaChunk = 0;
static bool otaNakSent = false;
static char otaVer[17] = "";
static bool wifiOtaUploading = false, cleanActive = false, slotConfirmed = false;

struct OtaSlot { uint16_t len; uint8_t d[OTA_MAX_PKT]; };
static OtaSlot otaRing[OTA_RING_SLOTS];
static volatile uint8_t otaHead = 0, otaTail = 0;
static volatile bool otaOverflow = false;
struct OtaCtl { uint8_t len; uint8_t d[40]; };
static OtaCtl otaCtl[4];
static volatile uint8_t ocHead = 0, ocTail = 0;

static inline bool otaActive() { return otaState != OTA_IDLE; }

static bool otaPush(const uint8_t* d, size_t n) {
  if (n == 0 || n > OTA_MAX_PKT) return false;
  bool ok;
  portENTER_CRITICAL(&mux);
  uint8_t nh = (otaHead + 1) % OTA_RING_SLOTS;
  ok = (nh != otaTail);
  if (ok) { otaRing[otaHead].len = (uint16_t)n; memcpy(otaRing[otaHead].d, d, n); otaHead = nh; }
  portEXIT_CRITICAL(&mux);
  return ok;
}
static bool otaPop(OtaSlot& out) {
  bool ok = false;
  portENTER_CRITICAL(&mux);
  if (otaTail != otaHead) { out = otaRing[otaTail]; otaTail = (otaTail + 1) % OTA_RING_SLOTS; ok = true; }
  portEXIT_CRITICAL(&mux);
  return ok;
}
static void otaRingClear() { portENTER_CRITICAL(&mux); otaTail = otaHead; portEXIT_CRITICAL(&mux); }
static bool ctlPush(const uint8_t* d, size_t n) {
  if (n == 0 || n > sizeof(otaCtl[0].d)) return false;
  bool ok;
  portENTER_CRITICAL(&mux);
  uint8_t nh = (ocHead + 1) % 4;
  ok = (nh != ocTail);
  if (ok) { otaCtl[ocHead].len = (uint8_t)n; memcpy(otaCtl[ocHead].d, d, n); ocHead = nh; }
  portEXIT_CRITICAL(&mux);
  return ok;
}
static bool ctlPop(OtaCtl& out) {
  bool ok = false;
  portENTER_CRITICAL(&mux);
  if (ocTail != ocHead) { out = otaCtl[ocTail]; ocTail = (ocTail + 1) % 4; ok = true; }
  portEXIT_CRITICAL(&mux);
  return ok;
}

static void imgReset() { img.fill = 0; img.hdrOk = false; img.tagPos = 0; img.tagFound = false; }

static uint8_t imgValidateHeader(const uint8_t* h) {
  if (h[0] != 0xE9) return OE_BAD_HDR;                       // ESP image magic
  if (rd16(h + 12) != 0) return OE_BAD_HDR;                  // chip id 0 = ESP32
  if (rd32(h + 32) != 0xABCD5432UL) return OE_BAD_HDR;       // esp_app_desc_t magic
  const esp_app_desc_t* run = esp_ota_get_app_description();
  if (run) {
    if (rd32(h + 36) < run->secure_version) return OE_VERSION;
#if OTA_CHECK_PROJECT
    if (strncmp((const char*)h + 80, run->project_name, 32) != 0) return OE_BAD_HDR;
#endif
  }
  return OE_NONE;
}

// Feed image bytes: scans for the identity tag, validates the header once the
// first OTA_HDR_BYTES are in, then writes everything to the Update library.
static uint8_t imgFeed(ImgCheck& c, const uint8_t* d, size_t n) {
  for (size_t i = 0; i < n; i++) {
    uint8_t ch = d[i];
    if (ch == (uint8_t)FW_ID_TAG[c.tagPos]) { if (++c.tagPos == FW_TAG_LEN) { c.tagFound = true; c.tagPos = 0; } }
    else c.tagPos = (ch == (uint8_t)FW_ID_TAG[0]) ? 1 : 0;
  }
  if (!c.hdrOk) {
    size_t need = OTA_HDR_BYTES - c.fill;
    size_t take = n < need ? n : need;
    memcpy(c.hdr + c.fill, d, take);
    c.fill += (uint16_t)take;
    if (c.fill < OTA_HDR_BYTES) return OE_NONE;               // still buffering the header
    uint8_t e = imgValidateHeader(c.hdr);
    if (e) return e;
    c.hdrOk = true;
    if (Update.write(c.hdr, OTA_HDR_BYTES) != OTA_HDR_BYTES) return OE_FLASH;
    d += take; n -= take;
  }
  if (n && Update.write((uint8_t*)d, n) != n) return OE_FLASH;
  return OE_NONE;
}

static uint32_t semver(const char* s) {
  unsigned long a = 0, b = 0, c = 0;
  sscanf(s, "%lu.%lu.%lu", &a, &b, &c);
  return (uint32_t)(a * 1000000UL + b * 1000UL + c);
}

static void otaNotify(uint8_t op, const uint8_t* extra, uint8_t n) {
  uint8_t b[12];
  b[0] = op;
  if (n && extra) memcpy(b + 1, extra, n);
  bleSend(chOctl, b, (size_t)n + 1);
}
static void otaError(uint8_t code) { otaNotify(0x8E, &code, 1); }
static void otaAbort(uint8_t code, bool notify) {
  if (otaState != OTA_IDLE || Update.isRunning()) Update.abort();
  otaState = OTA_IDLE; otaRingClear(); otaOverflow = false;
  if (notify && code) otaError(code);
  toast("OTA ABORTED", 2500); statusDirty = true; dirty = true;
}
static void otaSendAck() {
  uint8_t r[6];
  r[0] = otaExpSeq & 0xFF; r[1] = otaExpSeq >> 8;
  r[2] = otaWritten & 0xFF; r[3] = (otaWritten >> 8) & 0xFF; r[4] = (otaWritten >> 16) & 0xFF; r[5] = (otaWritten >> 24) & 0xFF;
  otaNotify(0x81, r, 6);
  otaLastAck = millis(); otaPktsSinceAck = 0;
}

static void otaBegin(const uint8_t* p, size_t n) {
  if (otaState != OTA_IDLE) { otaError(OE_BUSY); return; }
  if (n < 30 || memcmp(p + 1, "ADIO", 4) != 0 || p[5] != OTA_PROTO_VER) { otaError(OE_BAD_HDR); return; }
  if (streamActive) { otaError(OE_STREAM); return; }
  if (cleanActive || wifiOtaUploading) { otaError(OE_BUSY); return; }
  if (!battAllowOta()) { otaError(OE_BATT); return; }
  uint32_t total = rd32(p + 6), crc = rd32(p + 10);
  char ver[17]; memcpy(ver, p + 14, 16); ver[16] = 0;
  const esp_partition_t* nxt = esp_ota_get_next_update_partition(NULL);
  if (!nxt || total < OTA_MIN_SIZE || total > nxt->size) { otaError(OE_SIZE); return; }
#if !OTA_ALLOW_DOWNGRADE
  if (semver(ver) < semver(FW_VERSION)) { otaError(OE_VERSION); return; }
#endif
  if (wifiState != WF_OFF) wifiStop("OTA");                   // free the radio + RAM for BLE
  if (!Update.begin(total, U_FLASH)) { otaError(OE_FLASH); return; }
  imgReset();
  otaTotal = total; otaCrcExp = crc; otaCrcRun = 0xFFFFFFFFUL; otaWritten = 0; otaExpSeq = 0;
  otaPktsSinceAck = 0; otaNakSent = false; otaOverflow = false;
  strlcpy(otaVer, ver, sizeof(otaVer));
  otaRingClear();
  uint16_t att = bleMtu > 3 ? (uint16_t)(bleMtu - 3) : 20;
  if (att > OTA_MAX_PKT) att = OTA_MAX_PKT;
  otaChunk = att - 2;                                          // minus 2 byte sequence header
  otaState = OTA_RX; otaLastRx = millis(); otaLastAck = otaLastRx; battLowSince = 0;
  uint8_t r[3] = { (uint8_t)(otaChunk & 0xFF), (uint8_t)(otaChunk >> 8), OTA_WINDOW };
  otaNotify(0x80, r, 3);
  statusDirty = true; dirty = true;
}

static void otaFinish(uint32_t now) {
  if (otaState != OTA_RX) { otaError(OE_BAD_CMD); return; }
  if (otaWritten != otaTotal || !img.hdrOk) { otaAbort(OE_INCOMPLETE, true); return; }
  if ((otaCrcRun ^ 0xFFFFFFFFUL) != otaCrcExp) { otaAbort(OE_CRC, true); return; }
  if (!img.tagFound) { otaAbort(OE_TAG, true); return; }
  if (!Update.end(true)) { otaAbort(OE_FLASH, true); return; }  // commits + selects new boot slot
  otaState = OTA_IDLE;
  otaNotify(0x82, nullptr, 0);
  toast("UPDATED - REBOOT", 3000);
  rebootAt = now + 1500;
  statusDirty = true; dirty = true;
}

static void otaPump(uint32_t now) {
  if (otaOverflow && otaState == OTA_RX) { otaAbort(OE_OVERFLOW, true); }
  OtaSlot s;
  while (otaState == OTA_RX && otaPop(s)) {
    if (s.len < 3) continue;
    uint16_t seq = rd16(s.d);
    int16_t diff = (int16_t)(seq - otaExpSeq);
    if (diff < 0) continue;                                    // duplicate
    if (diff > 0) {                                            // gap: ask the app to rewind
      if (!otaNakSent) { uint8_t r[2] = { (uint8_t)(otaExpSeq & 0xFF), (uint8_t)(otaExpSeq >> 8) }; otaNotify(0x8F, r, 2); otaNakSent = true; }
      continue;
    }
    otaNakSent = false;
    const uint8_t* pl = s.d + 2; size_t pn = s.len - 2;
    if (otaWritten + pn > otaTotal) { otaAbort(OE_SIZE, true); break; }
    otaCrcRun = crc32Update(otaCrcRun, pl, pn);
    uint8_t e = imgFeed(img, pl, pn);
    if (e) { otaAbort(e, true); break; }
    otaWritten += pn; otaExpSeq++; otaLastRx = now;
    if (++otaPktsSinceAck >= OTA_ACK_EVERY || otaWritten == otaTotal) otaSendAck();
    esp_task_wdt_reset();
  }
  if (otaState == OTA_IDLE) otaRingClear();                    // drop stray data

  OtaCtl c;
  while (ctlPop(c)) {
    switch (c.d[0]) {
      case 0x01: otaBegin(c.d, c.len); break;
      case 0x02: otaFinish(now); break;
      case 0x03: { bool was = otaState != OTA_IDLE; if (was) otaAbort(0, false); otaNotify(0x83, nullptr, 0); break; }
      case 0x04: if (otaState == OTA_RX) otaSendAck(); else { uint8_t z = 0; otaNotify(0x84, &z, 1); } break;
      default: otaError(OE_BAD_CMD); break;
    }
  }

  if (otaState == OTA_RX) {
    if (now - otaLastRx > OTA_RX_TIMEOUT_MS) otaAbort(OE_TIMEOUT, true);
    else if (battKnown && battMv < BATT_ABORT_MV) {
      if (!battLowSince) battLowSince = now;
      else if (now - battLowSince > BATT_ABORT_MS) otaAbort(OE_BATT_DROP, true);
    } else {
      battLowSince = 0;
      if (now - otaLastAck > 500 && otaWritten < otaTotal) otaSendAck();   // re-sync after a lost ACK
    }
  }
}

// ============================================================================
// 10. STORAGE MANAGER  (JSON status, LittleFS file delete, inactive-slot erase)
// ============================================================================
static const esp_partition_t* cleanPart = nullptr;
static uint32_t cleanOff = 0, cleanSize = 0;
static char storJson[600];

static const char* otaImgStateName(const esp_partition_t* p) {
  esp_ota_img_states_t st;
  if (!p || esp_ota_get_state_partition(p, &st) != ESP_OK) return "n/a";
  switch (st) {
    case ESP_OTA_IMG_NEW: return "new";
    case ESP_OTA_IMG_PENDING_VERIFY: return "pending";
    case ESP_OTA_IMG_VALID: return "valid";
    case ESP_OTA_IMG_INVALID: return "invalid";
    case ESP_OTA_IMG_ABORTED: return "aborted";
    default: return "undef";
  }
}
static bool standbyHasImage(const esp_partition_t* p) {
  uint8_t b = 0;
  return p && esp_partition_read(p, 0, &b, 1) == ESP_OK && b == 0xE9;
}
static bool cleanAllowed(const esp_partition_t* standby) {
  return slotConfirmed && standbyHasImage(standby) && !streamActive && !otaActive() && !wifiOtaUploading && !cleanActive;
}

static void fsWalk(const char* dir, uint8_t depth, JBuf& j, int& count, bool& more) {
  File d = LittleFS.open(dir);
  if (!d || !d.isDirectory()) return;
  File f = d.openNextFile();
  while (f) {
    char path[96];
    snprintf(path, sizeof(path), "%s/%s", strcmp(dir, "/") == 0 ? "" : dir, f.name());
    if (f.isDirectory()) {
      if (depth < 2) fsWalk(path, depth + 1, j, count, more);
    } else {
      if (count >= 10 || j.n + strlen(path) * 2 + 40 > j.cap - 40) { more = true; break; }
      j.add("%s{\"p\":", count ? "," : ""); j.str(path); j.add(",\"s\":%u}", (unsigned)f.size());
      count++;
    }
    f = d.openNextFile();
  }
}

static const char* buildStorageJson() {
  JBuf j = { storJson, sizeof(storJson), 0, false };
  const esp_partition_t* run = esp_ota_get_running_partition();
  const esp_partition_t* nxt = esp_ota_get_next_update_partition(NULL);
  j.add("{\"flash\":{\"chip\":%u,\"slot\":%u,\"sketch\":%u,\"sketchFree\":%u},",
        (unsigned)ESP.getFlashChipSize(), (unsigned)(run ? run->size : 0),
        (unsigned)ESP.getSketchSize(), (unsigned)ESP.getFreeSketchSpace());
  j.add("\"heap\":{\"free\":%u,\"min\":%u},", (unsigned)ESP.getFreeHeap(), (unsigned)ESP.getMinFreeHeap());
  j.add("\"ota\":{\"active\":\"%s\",\"standby\":\"%s\",\"standbyUsed\":%s,\"state\":\"%s\",\"confirmed\":%s,\"canClean\":%s},",
        run ? run->label : "?", nxt ? nxt->label : "?", standbyHasImage(nxt) ? "true" : "false",
        otaImgStateName(run), slotConfirmed ? "true" : "false", cleanAllowed(nxt) ? "true" : "false");
  size_t total = fsOk ? LittleFS.totalBytes() : 0, used = fsOk ? LittleFS.usedBytes() : 0;
  j.add("\"fs\":{\"ok\":%s,\"total\":%u,\"used\":%u,\"free\":%u,\"files\":[",
        fsOk ? "true" : "false", (unsigned)total, (unsigned)used, (unsigned)(total > used ? total - used : 0));
  int count = 0; bool more = false;
  if (fsOk) fsWalk("/", 0, j, count, more);
  j.add("],\"more\":%s}}", more ? "true" : "false");
  if (j.over) { snprintf(storJson, sizeof(storJson), "{\"err\":\"overflow\"}"); }
  return storJson;
}

static bool fsPathOk(const char* p) {
  size_t n = strlen(p);
  if (n < 2 || n > 64 || p[0] != '/') return false;
  if (strstr(p, "..") || strstr(p, "//")) return false;
  for (size_t i = 0; i < n; i++) if ((uint8_t)p[i] < 0x20 || (uint8_t)p[i] > 0x7E) return false;
  return true;
}

static void cleanPump() {
  if (!cleanActive) return;
  if (streamActive || otaActive()) { cleanActive = false; sendResp("EVT:CLEAN_FAIL"); return; }
  uint32_t n = cleanSize - cleanOff;
  if (n > 16384) n = 16384;
  if (esp_partition_erase_range(cleanPart, cleanOff, n) != ESP_OK) {
    cleanActive = false; sendResp("EVT:CLEAN_FAIL"); dirty = true; return;
  }
  cleanOff += n; dirty = true;
  if (cleanOff >= cleanSize) { cleanActive = false; sendResp("EVT:CLEAN_DONE"); statusDirty = true; toast("OLD SLOT CLEARED", 2000); }
}

// ============================================================================
// 11. WI-FI (on demand, default OFF) + Wi-Fi OTA backup
// ============================================================================
static char wifiSsid[33], wifiPass[65];                        // session RAM only, never in NVS
static uint32_t wifiStartedAt = 0, wifiLastActivity = 0;
static char wifiOtaErr[24] = "";
static bool wifiOtaOk = false, httpRunning = false;
static char wifiIp[16] = "";

static void wifiScrub() { memset(wifiSsid, 0, sizeof(wifiSsid)); memset(wifiPass, 0, sizeof(wifiPass)); }

static void wifiStart(const char* ssid, const char* pass) {
  strlcpy(wifiSsid, ssid, sizeof(wifiSsid));
  strlcpy(wifiPass, pass, sizeof(wifiPass));
  WiFi.persistent(false);                                      // never write credentials to flash
  WiFi.setAutoReconnect(false);
  WiFi.mode(WIFI_STA);
  if (wifiPass[0]) WiFi.begin(wifiSsid, wifiPass); else WiFi.begin(wifiSsid);
  wifiState = WF_CONNECTING; wifiStartedAt = millis(); wifiLastActivity = wifiStartedAt;
  wifiIp[0] = 0; statusDirty = true; dirty = true;
}
static void wifiStop(const char* why) {
  if (httpRunning) { http.stop(); httpRunning = false; }
  if (wifiOtaUploading) { Update.abort(); wifiOtaUploading = false; }
  WiFi.disconnect(true, false);
  WiFi.mode(WIFI_OFF);
  wifiScrub();
  wifiState = WF_OFF; wifiIp[0] = 0;
  if (why && why[0]) { char b[40]; snprintf(b, sizeof(b), "EVT:WIFI_OFF:%s", why); sendResp(b); }
  statusDirty = true; dirty = true;
}

static bool httpAuth() {
  wifiLastActivity = millis();
  if (!http.authenticate("adi", APP_SECRET)) { http.requestAuthentication(); return false; }
  return true;
}
static void handleRoot() {
  if (!httpAuth()) return;
  char b[420];
  snprintf(b, sizeof(b),
    "<!doctype html><meta name=viewport content='width=device-width'><title>ADI Pet</title>"
    "<h3>ADI Desk Pet</h3><p>FW %s &middot; battery %d%%</p>"
    "<form method=POST action=/update enctype=multipart/form-data>"
    "<input type=file name=fw accept=.bin required> <input type=submit value='Update firmware'></form>",
    FW_VERSION, (int)battPct);
  http.send(200, "text/html", b);
}
static void handleUpdateDone() {
  if (!httpAuth()) return;
  if (wifiOtaOk) { http.send(200, "text/plain", "OK - rebooting"); rebootAt = millis() + 1500; }
  else http.send(500, "text/plain", wifiOtaErr[0] ? wifiOtaErr : "failed");
}
static void wifiOtaFail(const char* why) {
  strlcpy(wifiOtaErr, why, sizeof(wifiOtaErr));
  if (wifiOtaUploading) { Update.abort(); wifiOtaUploading = false; }
  wifiOtaOk = false; dirty = true;
}
static void handleUpload() {
  HTTPUpload& up = http.upload();
  wifiLastActivity = millis();
  if (up.status == UPLOAD_FILE_START) {
    wifiOtaErr[0] = 0; wifiOtaOk = false; wifiOtaUploading = false;
    if (!http.authenticate("adi", APP_SECRET)) { strlcpy(wifiOtaErr, "auth", sizeof(wifiOtaErr)); return; }
    if (streamActive || otaActive() || cleanActive) { strlcpy(wifiOtaErr, "busy", sizeof(wifiOtaErr)); return; }
    if (!battAllowOta()) { strlcpy(wifiOtaErr, "battery low", sizeof(wifiOtaErr)); return; }
    imgReset();
    if (!Update.begin(UPDATE_SIZE_UNKNOWN, U_FLASH)) { strlcpy(wifiOtaErr, "begin failed", sizeof(wifiOtaErr)); return; }
    wifiOtaUploading = true; toast("WIFI OTA...", 60000);
  } else if (up.status == UPLOAD_FILE_WRITE) {
    if (!wifiOtaUploading) return;
    esp_task_wdt_reset();
    uint8_t e = imgFeed(img, up.buf, up.currentSize);
    if (e) { char b[24]; snprintf(b, sizeof(b), "rejected code %u", e); wifiOtaFail(b); }
  } else if (up.status == UPLOAD_FILE_END) {
    if (!wifiOtaUploading) return;
    if (!img.hdrOk) wifiOtaFail("image too small");
    else if (!img.tagFound) wifiOtaFail("not ADI firmware");
    else if (!Update.end(true)) wifiOtaFail("flash error");
    else { wifiOtaUploading = false; wifiOtaOk = true; toast("UPDATED - REBOOT", 3000); }
  } else if (up.status == UPLOAD_FILE_ABORTED) {
    wifiOtaFail("aborted");
  }
}

static void wifiService(uint32_t now) {
  if (wifiState == WF_CONNECTING) {
    if (WiFi.status() == WL_CONNECTED) {
      wifiState = WF_ON; wifiLastActivity = now;
      strlcpy(wifiIp, WiFi.localIP().toString().c_str(), sizeof(wifiIp));
      wifiScrub();                                             // credentials no longer needed in our RAM
      http.begin(); httpRunning = true;
      char b[40]; snprintf(b, sizeof(b), "EVT:WIFI_ON:%s", wifiIp);
      sendResp(b); statusDirty = true; dirty = true;
    } else if (now - wifiStartedAt > WIFI_CONNECT_TIMEOUT_MS) {
      wifiStop("FAIL");
    }
  } else if (wifiState == WF_ON) {
    http.handleClient();
    if (!wifiOtaUploading && now - wifiLastActivity > WIFI_IDLE_OFF_MS) wifiStop("IDLE");
    else if (WiFi.status() != WL_CONNECTED && now - wifiLastActivity > 15000UL) wifiStop("LOST");
    else if (!battAllowRadio() && !wifiOtaUploading) wifiStop("BATT");
  }
}

// ============================================================================
// 12. RENDERING
// ============================================================================
static int8_t lookX = 0, lookY = 0, tLookX = 0, tLookY = 0;
static uint32_t nextLookAt = 0, nextBlinkAt = 2500, blinkStartAt = 0;
static bool blinking = false;
static int blinkAmt = 0;                                       // 0 open .. 100 closed
#define BLINK_MS 160

static Mood effectiveMood(uint32_t now) {
  if (tempMoodUntil && !reached(now, tempMoodUntil)) return tempMood;
  if (petAsleep) return M_SLEEP;
  return baseMood;
}
static void setTempMood(Mood m, uint32_t now) { tempMood = m; tempMoodUntil = now + TEMP_MOOD_MS; if (!tempMoodUntil) tempMoodUntil = 1; dirty = true; }

static void animateEyes(uint32_t now) {
  if (reached(now, nextLookAt)) {
    tLookX = (int8_t)random(-6, 7); tLookY = (int8_t)random(-3, 4);
    nextLookAt = now + (uint32_t)random(1500, 4000);
  }
  if (lookX < tLookX) lookX++; else if (lookX > tLookX) lookX--;
  if (lookY < tLookY) lookY++; else if (lookY > tLookY) lookY--;
  if (!blinking && reached(now, nextBlinkAt)) { blinking = true; blinkStartAt = now; }
  if (blinking) {
    uint32_t t = now - blinkStartAt;
    if (t >= BLINK_MS) { blinking = false; blinkAmt = 0; nextBlinkAt = now + (uint32_t)random(2500, 6000); }
    else blinkAmt = (int)(t < BLINK_MS / 2 ? t * 200 / BLINK_MS : (BLINK_MS - t) * 200 / BLINK_MS);
  }
}

static void textCenter(const char* s, int y, uint8_t size, bool white = true) {
  display.setTextSize(size);
  display.setTextColor(white ? SSD1306_WHITE : SSD1306_BLACK);
  int w = (int)strlen(s) * 6 * size;
  int x = (SCR_W - w) / 2; if (x < 0) x = 0;
  display.setCursor(x, y);
  display.print(s);
}
static void textAt(const char* s, int x, int y, uint8_t size, bool white = true) {
  display.setTextSize(size);
  display.setTextColor(white ? SSD1306_WHITE : SSD1306_BLACK);
  display.setCursor(x, y);
  display.print(s);
}
static void drawBar(int x, int y, int w, int h, int pct) {
  if (pct < 0) pct = 0;
  if (pct > 100) pct = 100;
  display.drawRect(x, y, w, h, SSD1306_WHITE);
  int fw = (w - 4) * pct / 100;
  if (fw > 0) display.fillRect(x + 2, y + 2, fw, h - 4, SSD1306_WHITE);
}
static void drawBatt(int x, int y, int pct) {
  display.drawRect(x, y, 16, 8, SSD1306_WHITE);
  display.fillRect(x + 16, y + 2, 2, 4, SSD1306_WHITE);
  int fw = (pct < 0 ? 0 : pct) * 12 / 100;
  if (fw > 0) display.fillRect(x + 2, y + 2, fw, 4, SSD1306_WHITE);
}

static void drawEye(int cx, int cy, Mood m, bool left, uint32_t now) {
  const uint16_t W = SSD1306_WHITE, B = SSD1306_BLACK;
  switch (m) {
    case M_NEUTRAL: {
      int h = 36 - (32 * blinkAmt) / 100;
      display.fillRoundRect(cx - 14 + lookX, cy - h / 2 + lookY, 28, h, 8, W);
    } break;
    case M_HAPPY:                                              // ^ ^
      for (int r = 11; r <= 14; r++) display.drawCircle(cx, cy + 8, r, W);
      display.fillRect(cx - 16, cy + 8, 33, 16, B);
      break;
    case M_SHY: {
      int h = 26 - (22 * blinkAmt) / 100;
      display.fillRoundRect(cx - 12 + 6, cy - h / 2 + 4, 24, h, 7, W);        // gaze aside
      for (int i = 0; i < 3; i++) display.drawLine(cx - 10 + i * 6, cy + 24, cx - 6 + i * 6, cy + 18, W);  // blush
    } break;
    case M_ANGRY: {
      int h = 30 - (26 * blinkAmt) / 100;
      display.fillRoundRect(cx - 14, cy - h / 2 + 2, 28, h, 5, W);
      if (blinkAmt < 50) {
        if (left) display.fillTriangle(cx - 16, cy - 22, cx + 16, cy - 22, cx + 16, cy - 2, B);
        else      display.fillTriangle(cx - 16, cy - 22, cx + 16, cy - 22, cx - 16, cy - 2, B);
      }
    } break;
    case M_SAD: {
      int h = 24 - (20 * blinkAmt) / 100;
      display.fillRoundRect(cx - 12, cy - h / 2 + 4, 24, h, 6, W);
      if (blinkAmt < 50) {
        if (left) display.fillTriangle(cx - 14, cy - 10, cx + 14, cy - 10, cx - 14, cy + 6, B);
        else      display.fillTriangle(cx - 14, cy - 10, cx + 14, cy - 10, cx + 14, cy + 6, B);
      }
      int ty = cy + 20 + (int)((now / 120) % 8);                              // tear
      display.fillCircle(left ? cx - 7 : cx + 7, ty, 2, W);
    } break;
    case M_LOVE: {
      int p = (int)((now / 220) % 2);
      display.fillCircle(cx - 6, cy - 4, 7 + p, W);
      display.fillCircle(cx + 6, cy - 4, 7 + p, W);
      display.fillTriangle(cx - 13 - p, cy - 1, cx + 13 + p, cy - 1, cx, cy + 16 + p, W);
    } break;
    case M_SURPRISED:
      display.drawCircle(cx, cy, 15, W); display.drawCircle(cx, cy, 14, W);
      display.fillCircle(cx + lookX / 2, cy + lookY / 2, 5, W);
      break;
    case M_SLEEP:
      display.fillRect(cx - 13, cy + 4, 26, 3, W);
      display.drawLine(cx - 13, cy + 4, cx - 15, cy + 1, W);
      display.drawLine(cx + 13, cy + 4, cx + 15, cy + 1, W);
      break;
    default: break;
  }
}
static void drawMouth(Mood m) {
  const uint16_t W = SSD1306_WHITE, B = SSD1306_BLACK;
  switch (m) {
    case M_HAPPY: case M_LOVE:
      display.drawCircle(64, 46, 9, W); display.drawCircle(64, 46, 10, W);
      display.fillRect(52, 34, 25, 12, B);
      break;
    case M_SAD:
      display.drawCircle(64, 62, 8, W); display.drawCircle(64, 62, 9, W);
      display.fillRect(52, 62, 25, 6, B);
      break;
    case M_ANGRY: display.fillRect(56, 52, 16, 2, W); break;
    case M_SURPRISED: display.drawCircle(64, 52, 5, W); break;
    case M_SHY:
      display.drawLine(58, 52, 62, 55, W); display.drawLine(62, 55, 66, 52, W); display.drawLine(66, 52, 70, 55, W);
      break;
    default: break;
  }
}
static void drawZzz(uint32_t now) {
  int n = 1 + (int)((now / 700) % 3);
  if (n >= 1) textAt("z", 88, 22, 1);
  if (n >= 2) textAt("Z", 98, 12, 1);
  if (n >= 3) textAt("Z", 108, 0, 2);
}

static void renderPet(uint32_t now) {
  Mood m = effectiveMood(now);
  animateEyes(now);
  drawEye(36, 26, m, true, now);
  drawEye(92, 26, m, false, now);
  drawMouth(m);
  if (m == M_SLEEP) drawZzz(now);
  if (battKnown && battPct <= 10 && ((now / 500) & 1)) drawBatt(108, 0, battPct);
}

static bool getLocalTm(struct tm& t) {
  if (!clockSet) return false;
  time_t e = (time_t)clkEpoch + (time_t)((millis() - clkMs) / 1000UL) + (time_t)clkTz * 60;
  gmtime_r(&e, &t);
  return true;
}
static void drawCoinShape(int cx, int cy, int r, float sx) {
  for (int dy = -r; dy <= r; dy++) {
    int hw = (int)(sqrtf((float)(r * r - dy * dy)) * sx);
    display.drawFastHLine(cx - hw, cy + dy, hw * 2 + 1, SSD1306_WHITE);
  }
}
static void renderCoin(uint32_t now, bool showCounts) {
  char b[24];
  if (showCounts) { snprintf(b, sizeof(b), "H:%u  T:%u", coin.nH, coin.nT); textCenter(b, 0, 1); }
  int cx = 64, cy = 30, r = 17;
  if (coin.tossing) {
    float ph = (now - coin.t0) * 0.016f;
    float sx = fabsf(cosf(ph)); if (sx < 0.08f) sx = 0.08f;
    cy -= (int)(fabsf(sinf((now - coin.t0) * 0.0026f)) * 8.0f);
    drawCoinShape(cx, cy, r, sx);
    textCenter("...", 52, 1);
  } else if (coin.have) {
    drawCoinShape(cx, cy, r, 1.0f);
    textCenter(coin.heads ? "H" : "T", cy - 10, 3, false);
    textCenter(coin.heads ? "HEADS" : "TAILS", 52, 1);
  } else {
    display.drawCircle(cx, cy, r, SSD1306_WHITE);
    textCenter("TOSS", 52, 1);
  }
}

static void renderKey(uint32_t now) {
  if (coinOverlayUntil && !reached(now, coinOverlayUntil)) { renderCoin(now, false); return; }
  char b[24];
  switch (keyCard) {
    case 0: {                                                   // badge
      uint8_t len = (uint8_t)strlen(badgeText); if (!len) len = 1;
      uint8_t sz = 4; while (sz > 1 && len * 6 * sz > 120) sz--;
      if (badgeStyle == 2) {
        display.fillRect(0, 0, SCR_W, SCR_H, SSD1306_WHITE);
        textCenter(badgeText, (SCR_H - 8 * sz) / 2, sz, false);
      } else if (badgeStyle == 1) {
        textCenter("=^.^=", 2, 1);
        uint8_t s2 = sz > 3 ? 3 : sz;
        textCenter(badgeText, 20, s2);
        textCenter("~ keyring ~", 54, 1);
      } else {
        display.drawRoundRect(0, 0, SCR_W, SCR_H, 6, SSD1306_WHITE);
        textCenter(badgeText, (SCR_H - 8 * sz) / 2, sz);
      }
    } break;
    case 1: {                                                   // clock
      struct tm t;
      if (getLocalTm(t)) {
        snprintf(b, sizeof(b), "%02d:%02d", t.tm_hour, t.tm_min); textCenter(b, 12, 3);
        snprintf(b, sizeof(b), ":%02d", t.tm_sec); textCenter(b, 40, 1);
        static const char* const wd[7] = { "Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat" };
        snprintf(b, sizeof(b), "%s %02d/%02d/%04d", wd[t.tm_wday % 7], t.tm_mday, t.tm_mon + 1, t.tm_year + 1900);
        textCenter(b, 52, 1);
      } else {
        uint32_t s = now / 1000;
        snprintf(b, sizeof(b), "%02lu:%02lu", (unsigned long)((s / 3600) % 100), (unsigned long)((s / 60) % 60));
        textCenter(b, 12, 3);
        textCenter("uptime - set time in app", 46, 1);
      }
    } break;
    default: {                                                  // status card
      snprintf(b, sizeof(b), battKnown ? "BAT %d%% %u.%02uV" : "BAT n/a", (int)battPct, (unsigned)(battMv / 1000), (unsigned)((battMv % 1000) / 10));
      textAt(b, 0, 2, 1);
      if (battKnown) drawBatt(108, 1, battPct);
      textAt(bleConnected ? (authed ? "BLE: linked" : "BLE: pairing") : "BLE: waiting", 0, 16, 1);
      snprintf(b, sizeof(b), "WiFi: %s", wifiState == WF_OFF ? "off" : (wifiState == WF_CONNECTING ? "connecting" : "on"));
      textAt(b, 0, 28, 1);
      snprintf(b, sizeof(b), "FW %s", FW_VERSION);
      textAt(b, 0, 40, 1);
      snprintf(b, sizeof(b), "Heap %uK", (unsigned)(ESP.getFreeHeap() / 1024));
      textAt(b, 0, 52, 1);
    } break;
  }
  for (uint8_t i = 0; i < 3; i++) {                              // card dots
    int x = 56 + i * 8;
    if (badgeStyle == 2 && keyCard == 0) continue;
    if (i == keyCard) display.fillCircle(x, 62, 1, keyCard == 0 && badgeStyle == 2 ? SSD1306_BLACK : SSD1306_WHITE);
    else display.drawPixel(x, 62, SSD1306_WHITE);
  }
}

static void renderMenu() {
  textAt("TOOLS", 0, 0, 1);
  display.drawFastHLine(0, 10, SCR_W, SSD1306_WHITE);
  for (uint8_t i = 0; i < TOOL_COUNT; i++) {
    int y = 14 + i * 12;
    if (i == menuIdx) { display.fillRect(0, y - 2, SCR_W, 11, SSD1306_WHITE); textAt(TOOL_NAMES[i], 8, y, 1, false); }
    else textAt(TOOL_NAMES[i], 8, y, 1);
  }
}

static void fmtMs(char* o, size_t c, uint32_t ms, bool tenths) {
  uint32_t s = ms / 1000;
  if (tenths) snprintf(o, c, "%02lu:%02lu.%lu", (unsigned long)((s / 60) % 100), (unsigned long)(s % 60), (unsigned long)((ms / 100) % 10));
  else snprintf(o, c, "%02lu:%02lu", (unsigned long)((s / 60) % 100), (unsigned long)(s % 60));
}

static void renderTool(uint32_t now) {
  char b[28];
  switch (tool) {
    case TOOL_STOPWATCH:
      textAt("STOPWATCH", 0, 0, 1);
      textAt(sw.running ? "RUN" : "PAUSE", 98, 0, 1);
      fmtMs(b, sizeof(b), swElapsed(now), true); textCenter(b, 20, 2);
      if (sw.lap) { fmtMs(b, sizeof(b), sw.lap, true); char l[32]; snprintf(l, sizeof(l), "LAP %s", b); textCenter(l, 42, 1); }
      textCenter("H:go L:lap R-hold:reset", 56, 1);
      break;
    case TOOL_TIMER: {
      snprintf(b, sizeof(b), "TIMER %um", tmrPresetMin); textAt(b, 0, 0, 1);
      textAt(tmr.running ? "RUN" : "PAUSE", 98, 0, 1);
      uint32_t rem = cdRemain(tmr, now);
      fmtMs(b, sizeof(b), rem + 999, false); textCenter(b, 14, 3);
      drawBar(8, 42, 112, 8, tmr.total ? (int)((uint64_t)(tmr.total - rem) * 100 / tmr.total) : 0);
      textCenter("H:go L:5/10m R-hold:rst", 56, 1);
    } break;
    case TOOL_POMODORO: {
      snprintf(b, sizeof(b), "%s  x%u", pomoFocus ? "FOCUS 25" : "BREAK 5", pomoCycles); textAt(b, 0, 0, 1);
      textAt(pomo.running ? "RUN" : "PAUSE", 98, 0, 1);
      uint32_t rem = cdRemain(pomo, now);
      fmtMs(b, sizeof(b), rem + 999, false); textCenter(b, 14, 3);
      drawBar(8, 42, 112, 8, pomo.total ? (int)((uint64_t)(pomo.total - rem) * 100 / pomo.total) : 0);
      textCenter("H:go L:skip R-hold:rst", 56, 1);
    } break;
    case TOOL_COIN:
      renderCoin(now, true);
      break;
    default: break;
  }
}

static void renderOta() {
  textCenter("UPDATING", 4, 2);
  if (otaActive()) {
    int pct = otaTotal ? (int)((uint64_t)otaWritten * 100 / otaTotal) : 0;
    char b[16]; snprintf(b, sizeof(b), "%d%%", pct);
    textCenter(b, 26, 2);
    drawBar(8, 50, 112, 10, pct);
  } else {
    textCenter("Wi-Fi OTA...", 30, 1);
    textCenter("do not power off", 46, 1);
  }
}
static void renderClean() {
  textCenter("CLEANING", 4, 2);
  textCenter("old OTA slot", 26, 1);
  drawBar(8, 44, 112, 10, cleanSize ? (int)((uint64_t)cleanOff * 100 / cleanSize) : 0);
}

static void render(uint32_t now) {
  if (!displayOk || !screenOn || streamActive) return;
  display.clearDisplay();
  if (otaActive() || wifiOtaUploading) renderOta();
  else if (cleanActive) renderClean();
  else {
    switch (mode) {
      case MODE_PET:  renderPet(now); break;
      case MODE_KEY:  renderKey(now); break;
      case MODE_MENU: renderMenu(); break;
      case MODE_TOOL: renderTool(now); break;
    }
    if (alertActive) {
      display.invertDisplay(((now / 300) & 1) != 0);
      display.fillRect(0, 18, SCR_W, 28, SSD1306_WHITE);
      textCenter(alertMsg, 24, 2, false);
    }
    if (toastUntil && !reached(now, toastUntil)) {
      display.fillRect(0, 54, SCR_W, 10, SSD1306_WHITE);
      textCenter(toastMsg, 55, 1, false);
    }
  }
  display.display();
}
static void showMessage(const char* m) {
  if (!displayOk) return;
  display.clearDisplay(); textCenter(m, 28, 1); display.display();
}

// ============================================================================
// 13. INPUT: pocket-safe pads, events, mode logic
// ============================================================================
struct Pad {
  uint8_t pin; bool activeLow; uint16_t lockout, longMs;
  bool raw = false, stable = false, held = false, ignoring = false, longFired = false, stuck = false, wasLong = false, everAccepted = false;
  uint32_t rawAt = 0, pressAt = 0, acceptedAt = 0;
  bool evPress = false, evRelease = false, evLong = false;
  Pad(uint8_t p, bool al, uint16_t lo, uint16_t lm) : pin(p), activeLow(al), lockout(lo), longMs(lm) {}
  void update(uint32_t now) {
    evPress = evRelease = evLong = false;
    int lvl = digitalRead(pin);
    bool r = activeLow ? (lvl == LOW) : (lvl == HIGH);
    if (r != raw) { raw = r; rawAt = now; }
    if (stable != raw && (now - rawAt) >= FILTER_MS) {
      stable = raw;
      if (stable) {
        if (everAccepted && (now - acceptedAt) < lockout) { ignoring = true; held = false; }   // inside lock-out window
        else { ignoring = false; held = true; everAccepted = true; acceptedAt = now; pressAt = now; longFired = false; stuck = false; evPress = true; }
      } else {
        if (held && !ignoring && !stuck) { evRelease = true; wasLong = longFired; }
        held = false; ignoring = false;
      }
    }
    if (held && !stuck) {
      uint32_t d = now - pressAt;
      if (d >= STUCK_MS) stuck = true;                                  // pocket / cover: ignore until release
      else if (longMs && !longFired && d >= longMs) { longFired = true; evLong = true; }
    }
  }
};
static Pad tHead(PIN_TOUCH_HEAD, false, TOUCH_LOCKOUT_MS, 0);
static Pad tLeft(PIN_TOUCH_LEFT, false, TOUCH_LOCKOUT_MS, 0);
static Pad tRight(PIN_TOUCH_RIGHT, false, TOUCH_LOCKOUT_MS, RIGHT_LONG_MS);
static Pad b1(PIN_BTN1, true, BTN_LOCKOUT_MS, BTN1_LONG_MS);
static Pad b2(PIN_BTN2, true, BTN_LOCKOUT_MS, 0);
static bool comboLatched = false, comboFired = false;
static uint32_t comboAt = 0, leftTapAt[3] = { 0, 0, 0 };
static uint8_t leftTapN = 0;
static uint32_t prefsSaveAt = 0;

static void prefsSoon() { prefsSaveAt = millis() + 4000; if (!prefsSaveAt) prefsSaveAt = 1; }
static void setBaseMode(Mode m) {
  baseMode = m; mode = m; dirty = true; statusDirty = true; prefsSoon();
}
static void toggleBaseMode() {
  setBaseMode(baseMode == MODE_PET ? MODE_KEY : MODE_PET);
  toast(baseMode == MODE_PET ? "PET MODE" : "KEY MODE");
}
static void safeRestart() {
  if (otaState != OTA_IDLE || wifiOtaUploading || Update.isRunning()) Update.abort();
  streamActive = false;
  showMessage("RESTARTING");
  if (wifiState != WF_OFF) wifiStop(nullptr);
  delay(300);
  ESP.restart();
}

static void dispatch(Ev e, uint32_t now) {
  if (!screenOn) { if (e == EV_B2_CLICK) screenSet(true); return; }     // pocket-safe: only B2 wakes
  if (e == EV_B2_CLICK) { screenSet(false); return; }
  markActivity(now);
  if (alertActive) { alertActive = false; if (displayOk) display.invertDisplay(false); return; }
  if (otaActive() || wifiOtaUploading || cleanActive) return;
  if (streamActive) { if (e == EV_B1_CLICK) streamStop("LOCAL"); return; }

  if (e == EV_B1_LONG) { toggleBaseMode(); return; }
  switch (mode) {
    case MODE_PET:
      if (e == EV_HEAD) setTempMood(M_HAPPY, now);
      else if (e == EV_LEFT) setTempMood(M_SHY, now);
      else if (e == EV_RIGHT) setTempMood(M_ANGRY, now);
      else if (e == EV_LEFT3) { mode = MODE_MENU; statusDirty = true; }
      break;
    case MODE_KEY:
      if (e == EV_HEAD) { if (keyCard != 0) keyCard = 0; else { badgeStyle = (badgeStyle + 1) % 3; prefsSoon(); } }
      else if (e == EV_LEFT) keyCard = (keyCard + 2) % 3;
      else if (e == EV_RIGHT) keyCard = (keyCard + 1) % 3;
      else if (e == EV_RIGHT_LONG) { coinToss(now); coinOverlayUntil = now + 2800; }
      else if (e == EV_LEFT3) { mode = MODE_MENU; statusDirty = true; }
      break;
    case MODE_MENU:
      if (e == EV_LEFT) menuIdx = (menuIdx + TOOL_COUNT - 1) % TOOL_COUNT;
      else if (e == EV_RIGHT) menuIdx = (menuIdx + 1) % TOOL_COUNT;
      else if (e == EV_RIGHT_LONG) { tool = (Tool)menuIdx; mode = MODE_TOOL; statusDirty = true; }
      else if (e == EV_B1_CLICK || e == EV_LEFT3) { mode = baseMode; statusDirty = true; }
      break;
    case MODE_TOOL:
      if (e == EV_B1_CLICK || e == EV_LEFT3) { mode = MODE_MENU; statusDirty = true; }
      else toolEvent(e, now);
      break;
  }
  dirty = true;
}

static void pollInputs(uint32_t now) {
  tHead.update(now); tLeft.update(now); tRight.update(now); b1.update(now); b2.update(now);

  if (b1.stable && b2.stable) {                                         // BTN1 + BTN2 held = soft reset
    if (!comboLatched) { comboLatched = true; comboAt = now; }
    else if (!comboFired && now - comboAt >= COMBO_RESTART_MS) { comboFired = true; safeRestart(); }
  }
  if (comboLatched) {                                                   // swallow clicks that belong to the combo
    b1.evRelease = b2.evRelease = false;
    if (!b1.stable && !b2.stable) { comboLatched = false; comboFired = false; }
  }

  if (tHead.evPress) dispatch(EV_HEAD, now);
  if (tLeft.evPress) {
    leftTapAt[0] = leftTapAt[1]; leftTapAt[1] = leftTapAt[2]; leftTapAt[2] = now;
    if (leftTapN < 3) leftTapN++;
    if (leftTapN >= 3 && now - leftTapAt[0] <= TRIPLE_WINDOW_MS) { leftTapN = 0; dispatch(EV_LEFT3, now); }
    else dispatch(EV_LEFT, now);
  }
  if (tRight.evLong) dispatch(EV_RIGHT_LONG, now);
  if (tRight.evRelease && !tRight.wasLong) dispatch(EV_RIGHT, now);
  if (b1.evRelease) dispatch(b1.wasLong ? EV_B1_LONG : EV_B1_CLICK, now);
  if (b2.evRelease) dispatch(EV_B2_CLICK, now);
}

// ============================================================================
// 14. BLE: server, characteristics, command parser
// ============================================================================
struct CmdSlot { uint8_t len; char s[CMD_MAX + 1]; };
static CmdSlot cmdQ[CMDQ_N];
static volatile uint8_t cmdHead = 0, cmdTail = 0;
static bool bleOk = false;

static bool cmdPush(const uint8_t* d, size_t n) {
  if (n == 0 || n > CMD_MAX) return false;
  bool ok;
  portENTER_CRITICAL(&mux);
  uint8_t nh = (cmdHead + 1) % CMDQ_N;
  ok = (nh != cmdTail);
  if (ok) { memcpy(cmdQ[cmdHead].s, d, n); cmdQ[cmdHead].s[n] = 0; cmdQ[cmdHead].len = (uint8_t)n; cmdHead = nh; }
  portEXIT_CRITICAL(&mux);
  return ok;
}
static bool cmdPop(CmdSlot& out) {
  bool ok = false;
  portENTER_CRITICAL(&mux);
  if (cmdTail != cmdHead) {
    out = cmdQ[cmdTail];
    memset(&cmdQ[cmdTail], 0, sizeof(CmdSlot));                    // wipe (may hold Wi-Fi credentials)
    cmdTail = (cmdTail + 1) % CMDQ_N; ok = true;
  }
  portEXIT_CRITICAL(&mux);
  return ok;
}

static void bleSend(BLECharacteristic* c, const uint8_t* d, size_t n) {
  if (!bleConnected || !c || n == 0) return;
  size_t maxn = bleMtu > 3 ? (size_t)(bleMtu - 3) : 20;
  if (n > maxn) n = maxn;
  c->setValue((uint8_t*)d, n);
  c->notify();
}
static void sendResp(const char* s) { bleSend(chCmd, (const uint8_t*)s, strlen(s)); }
static void respOk(const char* cmd, const char* extra = nullptr) {
  char b[96];
  if (extra) snprintf(b, sizeof(b), "OK:%s:%s", cmd, extra); else snprintf(b, sizeof(b), "OK:%s", cmd);
  sendResp(b);
}
static void respErr(const char* cmd, const char* code) {
  char b[64]; snprintf(b, sizeof(b), "ERR:%s:%s", code, cmd); sendResp(b);
}

static int buildStatus(char* b, size_t cap) {
  const char* ws = wifiState == WF_OFF ? "OFF" : (wifiState == WF_CONNECTING ? "CONN" : "ON");
  const char* os = otaActive() ? "rx" : (wifiOtaUploading ? "wifi" : (cleanActive ? "clean" : "idle"));
  return snprintf(b, cap,
    "{\"v\":\"%s\",\"mode\":\"%s\",\"mood\":\"%s\",\"scr\":%d,\"bat\":%d,\"mv\":%u,\"wifi\":\"%s\",\"ip\":\"%s\","
    "\"strm\":%d,\"ota\":\"%s\",\"heap\":%u,\"up\":%u,\"badge\":\"%s\",\"auth\":%d}",
    FW_VERSION, MODE_NAMES[mode], MOOD_NAMES[effectiveMood(millis())], screenOn ? 1 : 0, (int)battPct, (unsigned)battMv,
    ws, wifiIp, streamActive ? 1 : 0, os, (unsigned)ESP.getFreeHeap(), (unsigned)(millis() / 1000UL), badgeText, authed ? 1 : 0);
}
static void publishStatus() {
  static char b[256];
  int n = buildStatus(b, sizeof(b));
  if (n <= 0 || (size_t)n >= sizeof(b)) return;
  if (chStat) { chStat->setValue((uint8_t*)b, (size_t)n); }
  if (authed) bleSend(chStat, (const uint8_t*)b, (size_t)n);
  lastStatusAt = millis(); statusDirty = false;
}

static bool parseMood(const char* s, Mood& out) {
  for (uint8_t i = 0; i < M_COUNT; i++) if (eqCI(s, MOOD_NAMES[i])) { out = (Mood)i; return true; }
  return false;
}

static void execCommand(char* s) {
  size_t L = strlen(s);
  while (L && (s[L - 1] == '\r' || s[L - 1] == '\n')) s[--L] = 0;
  uint32_t now = millis();

  if (eqCI(s, "HELLO")) {
    char b[80]; snprintf(b, sizeof(b), "%s:%s:%d:%d", FW_ID_TAG, FW_VERSION, OTA_PROTO_VER, authed ? 1 : 0);
    respOk("HELLO", b); return;
  }
  if (startsCI(s, "AUTH:")) {
    if (authLockUntil && !reached(now, authLockUntil)) { respErr("AUTH", "LOCKED"); return; }
    if (ctEq(s + 5, APP_SECRET)) {
      authed = true; authFails = 0; authLockUntil = 0;
      respOk("AUTH"); toast("APP LINKED"); statusDirty = true;
    } else if (++authFails >= AUTH_MAX_FAILS) {
      authFails = 0; authLockUntil = now + AUTH_LOCKOUT_MS; if (!authLockUntil) authLockUntil = 1;
      respErr("AUTH", "LOCKED");
      if (bleServer) bleServer->disconnect(bleConnId);
    } else respErr("AUTH", "DENIED");
    return;
  }
  if (!authed) { respErr("CMD", "AUTH"); return; }

  if (startsCI(s, "MOOD:")) {
    Mood m;
    if (!parseMood(s + 5, m)) { respErr("MOOD", "BAD_ARG"); return; }
    baseMood = m; tempMoodUntil = 0; markActivity(now);
    respOk("MOOD", MOOD_NAMES[m]); statusDirty = true; return;
  }
  if (startsCI(s, "MODE:")) {
    if (streamActive || otaActive() || cleanActive || wifiOtaUploading) { respErr("MODE", streamActive ? "BUSY_STREAM" : "BUSY_OTA"); return; }
    const char* a = s + 5;
    if (eqCI(a, "PET")) setBaseMode(MODE_PET);
    else if (eqCI(a, "KEY")) setBaseMode(MODE_KEY);
    else if (eqCI(a, "MENU")) { mode = MODE_MENU; dirty = true; statusDirty = true; }
    else { respErr("MODE", "BAD_ARG"); return; }
    markActivity(now); respOk("MODE", a); return;
  }
  if (startsCI(s, "TEXT:")) {
    char t[13]; sanitizeText(t, sizeof(t), s + 5);
    if (!t[0]) { respErr("TEXT", "BAD_ARG"); return; }
    strlcpy(badgeText, t, sizeof(badgeText)); prefsSoon(); dirty = true; statusDirty = true;
    respOk("TEXT", badgeText); return;
  }
  if (startsCI(s, "SLEEP:")) {
    char a = s[6];
    if ((a != '0' && a != '1') || s[7]) { respErr("SLEEP", "BAD_ARG"); return; }
    screenSet(a == '0'); respOk("SLEEP", a == '1' ? "1" : "0"); return;
  }
  if (startsCI(s, "TIME:")) {
    char* end = nullptr;
    unsigned long ep = strtoul(s + 5, &end, 10);
    long tz = 0;
    if (end == s + 5 || ep < 1600000000UL) { respErr("TIME", "BAD_ARG"); return; }
    if (*end == ':') tz = strtol(end + 1, nullptr, 10);
    if (tz < -840 || tz > 840) { respErr("TIME", "BAD_ARG"); return; }
    clkEpoch = (uint32_t)ep; clkMs = now; clkTz = (int16_t)tz; clockSet = true; dirty = true;
    respOk("TIME"); return;
  }
  if (eqCI(s, "GET_STATUS")) { publishStatus(); respOk("GET_STATUS"); return; }

  if (startsCI(s, "WIFI:ON:")) {
    if (streamActive) { respErr("WIFI", "BUSY_STREAM"); return; }
    if (otaActive() || cleanActive || wifiOtaUploading) { respErr("WIFI", "BUSY_OTA"); return; }
    if (!battAllowRadio()) { respErr("WIFI", "BATT_LOW"); return; }
    if (wifiState != WF_OFF) { respErr("WIFI", "ALREADY_ON"); return; }
    char* ssid = s + 8;
    char* colon = strchr(ssid, ':');                           // SSID may not contain ':', password may
    if (!colon) { respErr("WIFI", "BAD_ARG"); return; }
    *colon = 0;
    const char* pass = colon + 1;
    size_t ls = strlen(ssid), lp = strlen(pass);
    if (ls < 1 || ls > 32 || lp > 63) { respErr("WIFI", "BAD_ARG"); return; }
    wifiStart(ssid, pass);
    respOk("WIFI_ON", "CONNECTING"); return;
  }
  if (eqCI(s, "WIFI:OFF")) {
    if (streamActive) { respErr("WIFI", "BUSY_STREAM"); return; }
    if (wifiOtaUploading) { respErr("WIFI", "BUSY_OTA"); return; }
    if (wifiState != WF_OFF) wifiStop(nullptr);
    respOk("WIFI_OFF"); return;
  }

  if (eqCI(s, "STREAM_START")) {
    if (otaActive() || cleanActive || wifiOtaUploading) { respErr("STREAM_START", "BUSY_OTA"); return; }
    if (!streamActive) streamStart(now);
    markActivity(now); respOk("STREAM_START"); return;
  }
  if (eqCI(s, "STREAM_STOP")) { streamStop("APP"); respOk("STREAM_STOP"); return; }

  if (eqCI(s, "GET_STORAGE")) {
    const char* j = buildStorageJson();
    size_t n = strlen(j);
    if (chStor) chStor->setValue((uint8_t*)j, n);
    char b[24]; snprintf(b, sizeof(b), "%u", (unsigned)n);
    respOk("GET_STORAGE", b); return;                           // app now reads the STORAGE characteristic
  }
  if (eqCI(s, "CLEAN_OLD_OTA")) {
    if (streamActive) { respErr("CLEAN_OLD_OTA", "BUSY_STREAM"); return; }
    if (otaActive() || cleanActive || wifiOtaUploading) { respErr("CLEAN_OLD_OTA", "BUSY_OTA"); return; }
    if (!slotConfirmed) { respErr("CLEAN_OLD_OTA", "NOT_CONFIRMED"); return; }
    const esp_partition_t* nxt = esp_ota_get_next_update_partition(NULL);
    if (!nxt || !standbyHasImage(nxt)) { respErr("CLEAN_OLD_OTA", "NO_IMAGE"); return; }
    cleanPart = nxt; cleanOff = 0; cleanSize = nxt->size; cleanActive = true;
    dirty = true; statusDirty = true; respOk("CLEAN_OLD_OTA", "STARTED"); return;
  }
  if (startsCI(s, "DELETE_FILE:")) {
    const char* p = s + 12;
    if (streamActive) { respErr("DELETE_FILE", "BUSY_STREAM"); return; }
    if (otaActive() || cleanActive || wifiOtaUploading) { respErr("DELETE_FILE", "BUSY_OTA"); return; }
    if (!fsOk) { respErr("DELETE_FILE", "NO_FS"); return; }
    if (!fsPathOk(p)) { respErr("DELETE_FILE", "BAD_ARG"); return; }
    if (!LittleFS.exists(p)) { respErr("DELETE_FILE", "NOT_FOUND"); return; }
    bool isDir; { File f = LittleFS.open(p); isDir = f && f.isDirectory(); }
    bool ok = isDir ? LittleFS.rmdir(p) : LittleFS.remove(p);
    if (ok) respOk("DELETE_FILE"); else respErr("DELETE_FILE", "FAIL");
    statusDirty = true; return;
  }
  respErr("CMD", "UNKNOWN");
}

class SrvCb : public BLEServerCallbacks {
  void onConnect(BLEServer* s, esp_ble_gatts_cb_param_t* p) override {
    (void)s; bleConnId = p->connect.conn_id; bleMtu = 23; authed = false; bleConnected = true; bleEvtConn = true;
  }
  void onDisconnect(BLEServer* s) override { (void)s; bleConnected = false; authed = false; bleEvtDisc = true; }
  void onMtuChanged(BLEServer* s, esp_ble_gatts_cb_param_t* p) override { (void)s; bleMtu = p->mtu.mtu; }
};
class CmdCb : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic* c) override { cmdPush(c->getData(), c->getLength()); }
};
class StrmCb : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic* c) override {
    if (!streamActive || !authed) return;
    const uint8_t* d = c->getData(); size_t n = c->getLength();
    if (n <= STREAM_HDR) return;
    uint8_t seq = d[0]; uint16_t off = rd16(d + 1); uint8_t flags = d[3];
    size_t pl = n - STREAM_HDR; const uint8_t* p = d + STREAM_HDR;
    if (flags & 0x01) { asmActive = false; asmFill = 0; haveLastSeq = false; }      // RESET: forget sequence state
    if (off == 0) {                                                                    // first chunk of a frame
      if (haveLastSeq && (int8_t)(seq - lastSeq) <= 0) { asmActive = false; streamDrops++; return; }  // stale / duplicate
      asmSeq = seq; asmFill = 0; asmActive = true;
    }
    if (!asmActive || seq != asmSeq || off != asmFill || (size_t)off + pl > FRAME_BYTES) { asmActive = false; streamDrops++; return; }
    memcpy(asmBuf + off, p, pl); asmFill += (uint16_t)pl;
    if (asmFill == FRAME_BYTES) {
      portENTER_CRITICAL(&mux);
      memcpy(showBuf, asmBuf, FRAME_BYTES); frameReady = true;
      portEXIT_CRITICAL(&mux);
      lastSeq = asmSeq; haveLastSeq = true; asmActive = false; streamFrames++;
      streamLastFrameAt = millis();
    }
  }
};
class OctlCb : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic* c) override { if (authed) ctlPush(c->getData(), c->getLength()); }
};
class OdatCb : public BLECharacteristicCallbacks {
  void onWrite(BLECharacteristic* c) override {
    if (!authed || otaState != OTA_RX) return;
    if (!otaPush(c->getData(), c->getLength())) otaOverflow = true;
  }
};

static void bleSetup() {
  char name[20];
  uint64_t mac = ESP.getEfuseMac();
  snprintf(name, sizeof(name), "ADI-PET-%02X%02X", (unsigned)((mac >> 32) & 0xFF), (unsigned)((mac >> 40) & 0xFF));
  BLEDevice::init(name);
  BLEDevice::setMTU(BLE_MTU_WANTED);
  BLEDevice::setEncryptionLevel(ESP_BLE_SEC_ENCRYPT_MITM);
  BLESecurity* sec = new BLESecurity();                       // passkey pairing + bonding (phone types BLE_PASSKEY)
  sec->setAuthenticationMode(ESP_LE_AUTH_REQ_SC_MITM_BOND);
  sec->setCapability(ESP_IO_CAP_OUT);
  sec->setInitEncryptionKey(ESP_BLE_ENC_KEY_MASK | ESP_BLE_ID_KEY_MASK);
  sec->setStaticPIN(BLE_PASSKEY);

  bleServer = BLEDevice::createServer();
  bleServer->setCallbacks(new SrvCb());
  BLEService* svc = bleServer->createService(BLEUUID(SVC_UUID), 32);

  const uint32_t RW = ESP_GATT_PERM_READ_ENC_MITM, WW = ESP_GATT_PERM_WRITE_ENC_MITM;
  chCmd = svc->createCharacteristic(CHR_CMD_UUID, BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_NOTIFY);
  chCmd->setAccessPermissions(WW | RW); chCmd->setCallbacks(new CmdCb());
  chStat = svc->createCharacteristic(CHR_STAT_UUID, BLECharacteristic::PROPERTY_READ | BLECharacteristic::PROPERTY_NOTIFY);
  chStat->setAccessPermissions(RW);
  chStor = svc->createCharacteristic(CHR_STOR_UUID, BLECharacteristic::PROPERTY_READ);
  chStor->setAccessPermissions(RW);
  chStrm = svc->createCharacteristic(CHR_STRM_UUID, BLECharacteristic::PROPERTY_WRITE_NR);
  chStrm->setAccessPermissions(WW); chStrm->setCallbacks(new StrmCb());
  chOctl = svc->createCharacteristic(CHR_OCTL_UUID, BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_NOTIFY);
  chOctl->setAccessPermissions(WW | RW); chOctl->setCallbacks(new OctlCb());
  chOdat = svc->createCharacteristic(CHR_ODAT_UUID, BLECharacteristic::PROPERTY_WRITE_NR);
  chOdat->setAccessPermissions(WW); chOdat->setCallbacks(new OdatCb());
#if ESP_ARDUINO_VERSION_MAJOR < 3
  chCmd->addDescriptor(new BLE2902());                         // CCCD (core 3.x adds it automatically)
  chStat->addDescriptor(new BLE2902());
  chOctl->addDescriptor(new BLE2902());
#endif
  chStor->setValue((uint8_t*)"{}", 2);
  svc->start();

  BLEAdvertising* adv = BLEDevice::getAdvertising();
  adv->addServiceUUID(SVC_UUID);
  adv->setScanResponse(true);
  adv->setMinInterval(0x140);                                  // 200 ms: battery friendly
  adv->setMaxInterval(0x190);
  BLEDevice::startAdvertising();
  bleOk = true;
}

// ============================================================================
// 15. SETUP + LOOP
// ============================================================================
// Keep a freshly flashed image "pending verify" until we have proven it healthy
// (see HEALTH_CONFIRM_MS below). Only has an effect on cores built with rollback.
extern "C" bool verifyRollbackLater() { return true; }

static void wdtSetup() {
#if ESP_ARDUINO_VERSION_MAJOR >= 3
  esp_task_wdt_config_t c; memset(&c, 0, sizeof(c));
  c.timeout_ms = 10000; c.idle_core_mask = 0; c.trigger_panic = true;
  esp_task_wdt_reconfigure(&c);
#else
  esp_task_wdt_init(10, true);
#endif
  esp_task_wdt_add(NULL);
}

void setup() {
  Serial.begin(115200);
  brownoutLatched = (esp_reset_reason() == ESP_RST_BROWNOUT);
  randomSeed(esp_random());

  prefs.begin("adi", false);
  { String b = prefs.getString("badge", "ADI"); sanitizeText(badgeText, sizeof(badgeText), b.c_str()); if (!badgeText[0]) strlcpy(badgeText, "ADI", sizeof(badgeText)); }
  badgeStyle = prefs.getUChar("style", 0) % 3;
  baseMode = prefs.getUChar("base", 0) == 1 ? MODE_KEY : MODE_PET;
  mode = baseMode;

  pinMode(PIN_TOUCH_HEAD, INPUT_PULLDOWN);
  pinMode(PIN_TOUCH_LEFT, INPUT_PULLDOWN);
  pinMode(PIN_TOUCH_RIGHT, INPUT_PULLDOWN);
  pinMode(PIN_BTN1, INPUT_PULLUP);
  pinMode(PIN_BTN2, INPUT_PULLUP);
#if BATT_SENSE_ENABLED
  pinMode(PIN_BATT, INPUT);
#endif

  Wire.begin(PIN_SDA, PIN_SCL);
  Wire.setClock(400000UL);
  Wire.setTimeOut(50);
  if (!oledProbe()) i2cRecover();
  if (oledInit()) {
    display.clearDisplay();
    textCenter("ADI", 10, 4);
    textCenter(FW_VERSION, 50, 1);
    display.display();
  }

  fsOk = LittleFS.begin(true);
  WiFi.persistent(false);
  WiFi.mode(WIFI_OFF);
  http.on("/", HTTP_GET, handleRoot);
  http.on("/update", HTTP_POST, handleUpdateDone, handleUpload);
  { static const char* hdrs[] = { "Authorization" }; http.collectHeaders(hdrs, 1); }

  bleSetup();
  delay(700);
  wdtSetup();
  lastActivity = millis();
  battSample(millis());
  dirty = true;
}

void loop() {
  uint32_t now = millis();
  esp_task_wdt_reset();

  battSample(now);
  pollInputs(now);

  if (bleEvtConn) { bleEvtConn = false; toast("BLE CONNECTED"); statusDirty = true; }
  if (bleEvtDisc) {
    bleEvtDisc = false;
    if (otaActive()) otaAbort(0, false);
    streamStop("DISCONNECT");
    toast("BLE LOST");
    BLEDevice::startAdvertising();
    statusDirty = true;
  }

  CmdSlot cs;
  for (uint8_t i = 0; i < 4 && cmdPop(cs); i++) { execCommand(cs.s); memset(&cs, 0, sizeof(cs)); }

  otaPump(now);
  cleanPump();
  streamPump(now);
  wifiService(now);
  toolsTick(now);

  // ---- timers / housekeeping ----
  if (mode == MODE_MENU && now - lastActivity > MENU_IDLE_MS) { mode = baseMode; dirty = true; statusDirty = true; }
  if (mode == MODE_PET && !petAsleep && baseMood == M_NEUTRAL && now - lastActivity > PET_IDLE_SLEEP_MS) { petAsleep = true; dirty = true; }
  if (SCREEN_AUTO_OFF_MS && screenOn && !streamActive && !otaActive() && now - lastActivity > SCREEN_AUTO_OFF_MS) screenSet(false);
  if (alertActive && reached(now, alertUntil)) { alertActive = false; if (displayOk) display.invertDisplay(false); dirty = true; }
  if (toastUntil && reached(now, toastUntil)) { toastUntil = 0; dirty = true; }
  if (coinOverlayUntil && reached(now, coinOverlayUntil)) { coinOverlayUntil = 0; dirty = true; }
  if (clockSet && now - clkMs >= 3600000UL) { uint32_t s = (now - clkMs) / 1000UL; clkEpoch += s; clkMs += s * 1000UL; }   // keep millis math wrap-safe
  if (prefsSaveAt && reached(now, prefsSaveAt)) {
    prefsSaveAt = 0;
    prefs.putString("badge", badgeText); prefs.putUChar("style", badgeStyle); prefs.putUChar("base", baseMode == MODE_KEY ? 1 : 0);
  }
  if (!slotConfirmed && bleOk && now >= HEALTH_CONFIRM_MS) {            // proven healthy: cancel rollback
    esp_ota_mark_app_valid_cancel_rollback();
    slotConfirmed = true; statusDirty = true;
  }
  if (rebootAt && reached(now, rebootAt)) { rebootAt = 0; delay(50); ESP.restart(); }

  // ---- status to the app ----
  if (bleConnected && authed && (now - lastStatusAt >= STATUS_PERIOD_MS || (statusDirty && now - lastStatusAt >= 300))) publishStatus();

  oledHealth(now);

  // ---- render ----
  if (screenOn && !streamActive) {
    bool anim = (mode == MODE_PET || mode == MODE_TOOL || mode == MODE_KEY || alertActive || (toastUntil != 0) || otaActive() || cleanActive || wifiOtaUploading);
    uint32_t interval = (mode == MODE_PET || otaActive()) ? UI_FRAME_PET_MS : (mode == MODE_KEY && keyCard != 1 && !coinOverlayUntil ? 500UL : UI_FRAME_OTHER_MS);
    if ((dirty || anim) && now - lastRender >= interval) { render(now); dirty = false; lastRender = now; }
  }

  delay(streamActive ? 1 : (screenOn ? 2 : 30));
}
