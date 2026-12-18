#pragma once
// ECHO OS 1.3.0: telemetry engine. Collects chip, power, memory, I/O and radio metrics and
// builds compact JSON packets (each under 236 bytes, so "TEL:" + JSON is one BLE notification at MTU 247).
// No BLE code in here: proto.h owns the characteristic, the lease and the send schedule.
//
//  t=1 live    power, chip, heap, radio, clock          every 2 s
//  t=2 io      touch/buttons, taps, screen, mood         every 2 s and at once when a pin changes
//  t=3 system  version, flash, LittleFS, MAC, reset      every 10 s and on request
//  t=4 files   LittleFS file list, 4 per page            every 10 s and on request
#include <Arduino.h>
#include <Wire.h>
#include <LittleFS.h>
#include <Preferences.h>
#include <esp_system.h>
#include <esp_ota_ops.h>
#include "config.h"

#define TEL_PERIOD_MS      2000UL
#define TEL_SYS_PERIOD_MS  10000UL
#define TEL_LEASE_MS       12000UL   // MON:ON must be repeated, otherwise telemetry stops (app crashed or left)
#define TEL_FILES_PER_PAGE 4
#define TEL_CONTRAST_FULL  0xCF      // Adafruit_SSD1306 default for the 3.3 V charge pump

#define TEL_IO_TOP    0x01
#define TEL_IO_LEFT   0x02
#define TEL_IO_RIGHT  0x04
#define TEL_IO_NEXT   0x08
#define TEL_IO_SELECT 0x10

struct TelemData {
  uint32_t taps[3] = {0, 0, 0};          // top, left, right: rising edges since boot
  uint8_t io = 0;                        // current pin state, see TEL_IO_*
  uint8_t ioPrev = 0;
  bool ioChanged = false;                // consumed by the sender
  uint32_t edgeAt[3] = {0, 0, 0};
  uint32_t bootCount = 0;
  const char* resetReason = "UNKNOWN";
  float tempC = 0.0f;
  uint32_t tempAt = 0;
  bool oledOk = true;
  uint32_t oledAt = 0;
  float vHist[4] = {0, 0, 0, 0};         // one battery sample every 10 s, used to guess charging
  uint8_t vFill = 0;
  uint32_t vAt = 0;
};
static TelemData T;

static inline const char* telResetName(esp_reset_reason_t r) {
  switch (r) {
    case ESP_RST_POWERON: return "POWERON";
    case ESP_RST_SW: return "SW_RESET";
    case ESP_RST_DEEPSLEEP: return "DEEPSLEEP";
    case ESP_RST_BROWNOUT: return "BROWNOUT";
    case ESP_RST_PANIC: return "PANIC";
    case ESP_RST_INT_WDT:
    case ESP_RST_TASK_WDT:
    case ESP_RST_WDT: return "WDT";
    case ESP_RST_EXT: return "EXT";
    default: return "UNKNOWN";
  }
}

// Call once in setup(), after LittleFS and before the first telemetry packet.
static inline void telemInit() {
  T.resetReason = telResetName(esp_reset_reason());
  Preferences p;
  if (p.begin("echo", false)) {   // boot counter (not a credential)
    T.bootCount = p.getUInt("bc", 0) + 1;
    p.putUInt("bc", T.bootCount);
    p.end();
  }
}

// Call every loop pass: cheap pin reads and edge counting (touch taps are counted here, independent of the gesture code).
static inline void telemPoll(uint32_t now) {
  uint8_t io = 0;
  if (digitalRead(PIN_TOUCH_TOP) == HIGH) io |= TEL_IO_TOP;
  if (digitalRead(PIN_TOUCH_LEFT) == HIGH) io |= TEL_IO_LEFT;
  if (digitalRead(PIN_TOUCH_RIGHT) == HIGH) io |= TEL_IO_RIGHT;
  if (digitalRead(PIN_BTN_1) == LOW) io |= TEL_IO_NEXT;
  if (digitalRead(PIN_BTN_2) == LOW) io |= TEL_IO_SELECT;
  for (int i = 0; i < 3; i++) {
    uint8_t bit = (uint8_t)(1 << i);
    if ((io & bit) && !(T.ioPrev & bit) && now - T.edgeAt[i] > 40) {
      T.taps[i]++;
      T.edgeAt[i] = now;
    }
  }
  if (io != T.ioPrev) T.ioChanged = true;
  T.io = io;
  T.ioPrev = io;
}

// Heuristic: the ADC cannot see a charger, so a battery voltage that climbs by 20 mV or more over
// 30 to 40 s is reported as charging. A full cell on a charger (flat voltage) reads as discharging.
static inline char telBatState(uint32_t now) {
  if (G.batteryPct < 0) return 'N';
  if (T.vFill == 0 || now - T.vAt >= 10000UL) {
    T.vAt = now;
    if (T.vFill < 4) {
      T.vHist[T.vFill++] = G.voltage;
    } else {
      for (int i = 0; i < 3; i++) T.vHist[i] = T.vHist[i + 1];
      T.vHist[3] = G.voltage;
    }
  }
  if (T.vFill >= 4 && G.voltage - T.vHist[0] >= 0.02f) return 'C';
  return G.lowBatt ? 'L' : 'D';
}

static inline float telTemp(uint32_t now) {
  if (T.tempAt == 0 || now - T.tempAt >= 1800UL) {
    float t = temperatureRead();
    T.tempC = (t > -50.0f && t < 200.0f) ? t : 0.0f;   // also rejects NaN (would break the JSON)
    T.tempAt = now ? now : 1;
  }
  return T.tempC;
}

static inline bool telOled(uint32_t now) {
  if (T.oledAt == 0 || now - T.oledAt >= 2000UL) {
    Wire.beginTransmission(OLED_ADDR);
    T.oledOk = (Wire.endTransmission() == 0);
    T.oledAt = now ? now : 1;
  }
  return T.oledOk;
}

static inline const char* telPageName() {
  if (M.on) return "MUSIC";
  static const char* const N[] = {"EYES", "CLOCK", "POMO", "NOTES"};
  return N[G.homePage < 4 ? G.homePage : 0];
}

// ---------- packet builders (return the length, 0 on overflow) ----------
static inline int telBuildLive(char* b, size_t cap, uint32_t now, int rssi, unsigned mtu) {
  char clk[10];
  formatClock(clk, sizeof(clk), true);
  uint32_t up = now / 1000UL;
  int n = snprintf(b, cap,
                   "{\"t\":1,\"bv\":%u,\"bp\":%d,\"bs\":\"%c\",\"tc\":%.1f,\"mhz\":%u,\"up\":%u,\"ht\":%u,\"hp\":%u,\"hm\":%u,\"hx\":%u,"
                   "\"rs\":%d,\"mtu\":%u,\"wf\":\"%s\",\"clk\":\"%s\"}",
                   (unsigned)(G.voltage * 1000.0f + 0.5f), G.batteryPct, telBatState(now), (double)telTemp(now),
                   (unsigned)getCpuFrequencyMhz(), (unsigned)up, (unsigned)(ESP.getHeapSize() / 1024), (unsigned)(ESP.getFreeHeap() / 1024),
                   (unsigned)(ESP.getMinFreeHeap() / 1024), (unsigned)(ESP.getMaxAllocHeap() / 1024), rssi, mtu,
                   G.wifiOn ? "AP" : "OFF", clk);
  return (n > 0 && (size_t)n < cap) ? n : 0;
}

static inline int telBuildIo(char* b, size_t cap, uint32_t now, bool asleep) {
  uint8_t contrast = G.screenOff ? 0 : (G.dimmed ? OLED_CONTRAST_DIM : TEL_CONTRAST_FULL);
  int n = snprintf(b, cap,
                   "{\"t\":2,\"io\":%u,\"tn\":[%u,%u,%u],\"scr\":\"%s\",\"pg\":\"%s\",\"md\":\"%s\",\"ct\":%u,\"sl\":%d,\"ol\":%d}",
                   (unsigned)T.io, (unsigned)T.taps[0], (unsigned)T.taps[1], (unsigned)T.taps[2], SCREEN_NAMES[screen],
                   telPageName(), MOOD_NAMES[G.mood < MOOD_COUNT ? G.mood : MOOD_IDLE], (unsigned)contrast, asleep ? 1 : 0,
                   telOled(now) ? 1 : 0);
  return (n > 0 && (size_t)n < cap) ? n : 0;
}

static inline int telBuildSys(char* b, size_t cap) {
  uint8_t mac[6] = {0, 0, 0, 0, 0, 0};
  esp_read_mac(mac, ESP_MAC_WIFI_STA);
  const esp_partition_t* run = esp_ota_get_running_partition();
  size_t total = LittleFS.totalBytes(), used = LittleFS.usedBytes();
  if (used > total) used = total;
  int n = snprintf(b, cap,
                   "{\"t\":3,\"fw\":\"%s\",\"chip\":\"ESP32-C3\",\"rr\":\"%s\",\"bc\":%u,\"fl\":%u,\"sk\":%u,\"fo\":%u,"
                   "\"ap\":\"%s\",\"fsT\":%u,\"fsU\":%u,\"fsF\":%u,\"mac\":\"%02X:%02X:%02X:%02X:%02X:%02X\",\"ip\":\"%s\"}",
                   FW_VERSION, T.resetReason, (unsigned)T.bootCount, (unsigned)(ESP.getFlashChipSize() / 1024),
                   (unsigned)(ESP.getSketchSize() / 1024), (unsigned)(ESP.getFreeSketchSpace() / 1024),
                   run ? run->label : "?", (unsigned)(total / 1024), (unsigned)(used / 1024),
                   (unsigned)((total - used) / 1024), mac[0], mac[1], mac[2], mac[3], mac[4], mac[5],
                   G.wifiOn ? "192.168.4.1" : "");
  return (n > 0 && (size_t)n < cap) ? n : 0;
}

// Files in the LittleFS root (the pet stores notes, boot.bin, anim.bin there). Page 0..; pages is set to the page count.
static inline int telBuildFiles(char* b, size_t cap, uint8_t page, uint8_t& pages) {
  int total = 0;
  {
    File d = LittleFS.open("/");
    if (d && d.isDirectory()) {
      File f = d.openNextFile();
      while (f) {
        if (!f.isDirectory()) total++;
        f = d.openNextFile();
      }
    }
  }
  pages = (uint8_t)((total + TEL_FILES_PER_PAGE - 1) / TEL_FILES_PER_PAGE);
  if (pages == 0) pages = 1;
  size_t pos = (size_t)snprintf(b, cap, "{\"t\":4,\"p\":%u,\"np\":%u,\"n\":%d,\"f\":[", (unsigned)page, (unsigned)pages, total);
  int idx = 0, put = 0;
  File d = LittleFS.open("/");
  if (d && d.isDirectory()) {
    File f = d.openNextFile();
    while (f) {
      if (!f.isDirectory()) {
        if (idx / TEL_FILES_PER_PAGE == page && put < TEL_FILES_PER_PAGE) {
          const char* nm = f.name();
          if (*nm == '/') nm++;
          char nb[28];
          size_t k = 0;
          for (; nm[k] && k < sizeof(nb) - 1; k++) nb[k] = (nm[k] == '"' || nm[k] == '\\' || (uint8_t)nm[k] < 0x20) ? '_' : nm[k];
          nb[k] = 0;
          int w = snprintf(b + pos, cap - pos, "%s[\"%s\",%u]", put ? "," : "", nb, (unsigned)f.size());
          if (w < 0 || pos + (size_t)w + 4 >= cap) return 0;
          pos += (size_t)w;
          put++;
        }
        idx++;
      }
      f = d.openNextFile();
    }
  }
  if (pos + 3 >= cap) return 0;
  b[pos++] = ']';
  b[pos++] = '}';
  b[pos] = 0;
  return (int)pos;
}
