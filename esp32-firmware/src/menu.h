#pragma once
#include <Adafruit_SSD1306.h>
#include "config.h"
#include "faces.h"

enum Screen : uint8_t {
  SCR_HOME, SCR_MENU, SCR_TIMER, SCR_STOPWATCH, SCR_ALARM,
  SCR_TOOLS, SCR_COIN, SCR_DICE, SCR_BREATH, SCR_SYS, SCR_OTA, SCR_STREAM
};

static const char* const SCREEN_NAMES[] = {
  "HOME", "MENU", "TIMER", "STOPWATCH", "ALARM", "TOOLS", "COIN", "DICE", "BREATH", "SYS", "OTA", "STREAM"
};

enum SoftKey : uint8_t { KEY_BACK, KEY_NEXT, KEY_OPEN, KEY_NEXT_LONG };

static Screen screen = SCR_HOME;
static int menuIdx = 0, toolIdx = 0, presetIdx = 1, alarmIdx = 1;
static int coinResult = -1, diceResult = 0;
static uint32_t toolAnimStart = 0, breathStart = 0;

static const char* const MENU_ITEMS[] = {"Study Timer", "Stopwatch", "Study Alarm", "Mini-Tools", "Battery & Sys"};
static const char* const TOOL_ITEMS[] = {"Coin Flip", "Dice Roll", "Breathing"};
static const uint16_t TIMER_PRESETS[] = {15, 25, 45, 60};
static const uint16_t ALARM_PRESETS[] = {1, 5, 10, 15, 30, 60};

// ---------- Actions (shared with the REST API) ----------
static inline void timerStart(uint32_t minutes = 0) {
  if (minutes > 0) {
    G.timerPresetMs = minutes * 60000UL;
    G.timerLeftMs = G.timerPresetMs;
  } else if (G.timerLeftMs == 0) {
    G.timerLeftMs = G.timerPresetMs;
  }
  G.timerRunning = true;
  G.timerTick = millis();
  wakeUp();
}

static inline void timerPause() { G.timerRunning = false; }

static inline void timerReset() {
  G.timerRunning = false;
  G.timerLeftMs = G.timerPresetMs;
}

static inline void alarmSetMinutes(uint32_t minutes) {
  G.alarmRinging = false;
  G.alarmSet = minutes > 0;
  G.alarmDurationMs = minutes * 60000UL;
  G.alarmStart = millis();
}

static inline void alarmDismiss() {
  G.alarmRinging = false;
  G.alarmSet = false;
  wakeUp();
}

// Call every loop, on any screen
static inline void serviceClocks() {
  uint32_t now = millis();
  if (G.timerRunning) {
    uint32_t dt = now - G.timerTick;
    G.timerTick = now;
    if (dt >= G.timerLeftMs) {
      G.timerRunning = false;
      G.timerLeftMs = G.timerPresetMs;
      screen = SCR_HOME;
      G.homePage = 0;   // show the celebration on the eyes page
      wakeUp();
      G.timerDoneMin = (uint16_t)(G.timerPresetMs / 60000UL);   // protoLoop sends EVT:TIMER_DONE
      G.celebrateUntil = now + 7000UL;
      setMood(MOOD_HAPPY, 7000);
      showPopup("STUDY DONE! BREAK :)", 6000);
      fxNotify(800);
    } else {
      G.timerLeftMs -= dt;
    }
  }
  if (G.alarmSet && !G.alarmRinging && now - G.alarmStart >= G.alarmDurationMs) {
    G.alarmRinging = true;
    wakeUp();
  }
}

// ---------- Input ----------
static inline void menuToggle() {
  screen = (screen == SCR_HOME) ? SCR_MENU : SCR_HOME;
  menuIdx = 0;
  wakeUp();
}

static inline void menuKey(SoftKey k) {
  wakeUp();
  switch (screen) {
    case SCR_HOME:
      break;
    case SCR_MENU:
      if (k == KEY_BACK) screen = SCR_HOME;
      else if (k == KEY_NEXT) menuIdx = (menuIdx + 1) % 5;
      else if (k == KEY_OPEN) {
        const Screen targets[] = {SCR_TIMER, SCR_STOPWATCH, SCR_ALARM, SCR_TOOLS, SCR_SYS};
        screen = targets[menuIdx];
      }
      break;
    case SCR_TIMER:
      if (k == KEY_BACK) screen = SCR_MENU;
      else if (k == KEY_NEXT) presetIdx = (presetIdx + 1) % 4;
      else if (k == KEY_NEXT_LONG) timerReset();
      else if (k == KEY_OPEN) {
        uint32_t ms = TIMER_PRESETS[presetIdx] * 60000UL;
        if (ms != G.timerPresetMs) {
          timerStart(TIMER_PRESETS[presetIdx]);
          screen = SCR_HOME;
        } else if (G.timerRunning) {
          timerPause();
        } else {
          timerStart();
          screen = SCR_HOME;
        }
      }
      break;
    case SCR_STOPWATCH:
      if (k == KEY_BACK) screen = SCR_MENU;
      else if (k == KEY_NEXT) {
        G.swRunning = false;
        G.swAccumMs = 0;
      } else if (k == KEY_OPEN) {
        if (G.swRunning) G.swAccumMs += millis() - G.swStart;
        else G.swStart = millis();
        G.swRunning = !G.swRunning;
      }
      break;
    case SCR_ALARM:
      if (k == KEY_BACK) screen = SCR_MENU;
      else if (k == KEY_NEXT) alarmIdx = (alarmIdx + 1) % 6;
      else if (k == KEY_OPEN) alarmSetMinutes(G.alarmSet ? 0 : ALARM_PRESETS[alarmIdx]);
      break;
    case SCR_TOOLS:
      if (k == KEY_BACK) screen = SCR_MENU;
      else if (k == KEY_NEXT) toolIdx = (toolIdx + 1) % 3;
      else if (k == KEY_OPEN) {
        if (toolIdx == 0) { screen = SCR_COIN; coinResult = -1; }
        else if (toolIdx == 1) { screen = SCR_DICE; diceResult = 0; }
        else { screen = SCR_BREATH; breathStart = millis(); }
      }
      break;
    case SCR_COIN:
      if (k == KEY_BACK) screen = SCR_TOOLS;
      else if (k == KEY_OPEN) { coinResult = (int)(esp_random() % 2); toolAnimStart = millis(); }
      break;
    case SCR_DICE:
      if (k == KEY_BACK) screen = SCR_TOOLS;
      else if (k == KEY_OPEN) { diceResult = 1 + (int)(esp_random() % 6); toolAnimStart = millis(); }
      break;
    case SCR_BREATH:
      if (k == KEY_BACK) screen = SCR_TOOLS;
      break;
    case SCR_SYS:
      if (k == KEY_BACK) screen = SCR_MENU;
      else if (k == KEY_NEXT) G.wifiReq = G.wifiOn ? WIFI_REQ_OFF : WIFI_REQ_ON;
      else if (k == KEY_OPEN) { G.wifiReq = WIFI_REQ_ON; screen = SCR_OTA; }
      break;
    case SCR_OTA:
      if (k == KEY_BACK) screen = SCR_SYS;
      break;
    case SCR_STREAM:
      if (k == KEY_BACK) G.streamStopReq = true;   // protoLoop ends the stream and returns home
      break;
  }
}

// ---------- Drawing ----------
static inline void centerText(Adafruit_SSD1306& d, const char* s, int y, int size) {
  d.setTextSize(size);
  d.setCursor((SCREEN_W - (int)strlen(s) * 6 * size) / 2, y);
  d.print(s);
}

static inline void softKeys(Adafruit_SSD1306& d, const char* top, const char* right) {
  d.drawFastHLine(0, 54, SCREEN_W, SSD1306_WHITE);
  d.setTextSize(1);
  d.setCursor(0, 56);
  d.print("L:Back");
  d.setCursor(44, 56);
  d.print(top);
  d.setCursor(SCREEN_W - (int)strlen(right) * 6, 56);
  d.print(right);
}

static inline void title(Adafruit_SSD1306& d, const char* s) {
  d.fillRect(0, 0, SCREEN_W, 11, SSD1306_WHITE);
  d.setTextColor(SSD1306_BLACK);
  centerText(d, s, 2, 1);
  d.setTextColor(SSD1306_WHITE);
  if (G.keyLock) drawLockIcon(d, 118, 0);
}

static inline void listView(Adafruit_SSD1306& d, const char* const* items, int count, int sel) {
  int first = sel > 3 ? sel - 3 : 0;
  d.setTextSize(1);
  for (int i = first; i < count && i < first + 4; i++) {
    int y = 13 + (i - first) * 10;
    if (i == sel) {
      d.fillRect(0, y - 1, SCREEN_W, 10, SSD1306_WHITE);
      d.setTextColor(SSD1306_BLACK);
    }
    d.setCursor(4, y);
    d.print(i + 1);
    d.print(". ");
    d.print(items[i]);
    d.setTextColor(SSD1306_WHITE);
  }
}

#include "music_mode.h"
#include "pages.h"
#include "touch_mapper.h"

// BTN2 on the home pages: the action depends on the page
static inline void pageSelect(uint8_t clicks) {
  wakeUp();
  switch (G.homePage) {
    case 0:
      if (clicks == 1) {
        static const Mood reactions[] = {MOOD_HAPPY, MOOD_WINK, MOOD_SURPRISED, MOOD_WHISTLE};
        setMood(reactions[random(4)], 1800);
      } else {
        G.keyLock = !G.keyLock;
        showPopup(G.keyLock ? "KEYS LOCKED" : "KEYS UNLOCKED");
      }
      break;
    case 1:
      G.use24h = !G.use24h;
      showPopup(G.use24h ? "24 HOUR CLOCK" : "12 HOUR CLOCK");
      break;
    case 2:
      if (clicks == 1) {
        if (G.timerRunning) timerPause();
        else if (G.timerLeftMs == G.timerPresetMs && G.timerPresetMs != POMODORO_MIN * 60000UL) timerStart(POMODORO_MIN);
        else timerStart();
      } else {
        G.timerPresetMs = POMODORO_MIN * 60000UL;
        timerReset();
        showPopup("POMODORO RESET");
      }
      break;
    default:
      notesScroll(clicks == 1);
      break;
  }
}

static inline void drawScreen(Adafruit_SSD1306& d) {
  char buf[32];
  uint32_t now = millis();
  switch (screen) {
    case SCR_HOME:
      drawHomePage(d);
      return;
    case SCR_MENU:
      title(d, "ECHO MENU");
      listView(d, MENU_ITEMS, 5, menuIdx);
      softKeys(d, "Top:Next", "R:Open");
      break;
    case SCR_TIMER: {
      title(d, "Study Timer");
      snprintf(buf, sizeof(buf), "Preset: %u min", TIMER_PRESETS[presetIdx]);
      centerText(d, buf, 15, 1);
      uint32_t s = (G.timerLeftMs + 999) / 1000;
      snprintf(buf, sizeof(buf), "%02u:%02u", (unsigned)(s / 60), (unsigned)(s % 60));
      centerText(d, buf, 28, 2);
      centerText(d, "Hold Top = Reset", 45, 1);
      bool same = TIMER_PRESETS[presetIdx] * 60000UL == G.timerPresetMs;
      softKeys(d, "Top:Next", (same && G.timerRunning) ? "R:Pause" : "R:Go");
      break;
    }
    case SCR_STOPWATCH: {
      title(d, "Stopwatch");
      uint32_t ms = G.swAccumMs + (G.swRunning ? now - G.swStart : 0);
      snprintf(buf, sizeof(buf), "%02u:%02u.%u", (unsigned)(ms / 60000), (unsigned)((ms / 1000) % 60),
               (unsigned)((ms / 100) % 10));
      centerText(d, buf, 24, 2);
      softKeys(d, "Top:Rst", G.swRunning ? "R:Stop" : "R:Go");
      break;
    }
    case SCR_ALARM:
      title(d, "Study Alarm");
      if (G.alarmSet) {
        uint32_t el = now - G.alarmStart;
        uint32_t s = el >= G.alarmDurationMs ? 0 : (G.alarmDurationMs - el + 999) / 1000;
        snprintf(buf, sizeof(buf), "%02u:%02u", (unsigned)(s / 60), (unsigned)(s % 60));
        centerText(d, "Rings in", 15, 1);
      } else {
        snprintf(buf, sizeof(buf), "%u min", ALARM_PRESETS[alarmIdx]);
        centerText(d, "Set countdown", 15, 1);
      }
      centerText(d, buf, 30, 2);
      softKeys(d, "Top:Next", G.alarmSet ? "R:Off" : "R:Set");
      break;
    case SCR_TOOLS:
      title(d, "Mini-Tools");
      listView(d, TOOL_ITEMS, 3, toolIdx);
      softKeys(d, "Top:Next", "R:Open");
      break;
    case SCR_COIN:
      title(d, "Coin Flip");
      if (coinResult < 0) centerText(d, "Press R", 26, 2);
      else if (now - toolAnimStart < 700) d.drawRoundRect(52, 20 + (int)((now / 60) % 8), 24, 24 - (int)((now / 60) % 8) * 2, 6, SSD1306_WHITE);
      else centerText(d, coinResult ? "HEADS" : "TAILS", 26, 2);
      softKeys(d, "", "R:Flip");
      break;
    case SCR_DICE:
      title(d, "Dice Roll");
      if (diceResult == 0) centerText(d, "Press R", 26, 2);
      else {
        int v = (now - toolAnimStart < 700) ? 1 + (int)((now / 70) % 6) : diceResult;
        snprintf(buf, sizeof(buf), "%d", v);
        d.drawRoundRect(46, 14, 36, 36, 6, SSD1306_WHITE);
        centerText(d, buf, 21, 3);
      }
      softKeys(d, "", "R:Roll");
      break;
    case SCR_BREATH: {
      title(d, "Breathe 4-4-4");
      uint32_t t = (now - breathStart) % 12000;
      int r;
      const char* phase;
      if (t < 4000) { phase = "IN"; r = 5 + (int)(t * 14 / 4000); }
      else if (t < 8000) { phase = "HOLD"; r = 19; }
      else { phase = "OUT"; r = 19 - (int)((t - 8000) * 14 / 4000); }
      d.drawCircle(40, 33, r, SSD1306_WHITE);
      d.setTextSize(2);
      d.setCursor(72, 26);
      d.print(phase);
      softKeys(d, "", "");
      break;
    }
    case SCR_SYS:
      title(d, "Battery & Sys");
      d.setTextSize(1);
      d.setCursor(0, 14);
      if (G.batteryPct < 0) snprintf(buf, sizeof(buf), "Batt: n/a");
      else snprintf(buf, sizeof(buf), "Batt: %d%%  %.2fV", G.batteryPct, G.voltage);
      d.print(buf);
      d.setCursor(0, 24);
      d.print("Wi-Fi/App: ");
      d.print(G.wifiOn ? "ON" : "OFF");
      d.setCursor(0, 34);
      d.print("Time: ");
      formatClock(buf, sizeof(buf), true);
      d.print(buf);
      d.setCursor(0, 44);
      snprintf(buf, sizeof(buf), "Free heap: %u KB", (unsigned)(ESP.getFreeHeap() / 1024));
      d.print(buf);
      softKeys(d, "Top:WiFi", "R:OTA");
      break;
    case SCR_STREAM:
      title(d, "Live Stream");
      centerText(d, "Waiting for", 20, 1);
      centerText(d, "phone frames...", 32, 1);
      softKeys(d, "", "");
      break;
    case SCR_OTA:
      title(d, "OTA Mode");
      d.setTextSize(1);
      d.setCursor(0, 15);
      d.print("SSID: " AP_SSID);
      d.setCursor(0, 27);
      d.print("PASS: " AP_PASS);
      d.setCursor(0, 39);
      d.print("IP: 192.168.4.1");
      softKeys(d, "", "");
      break;
  }
  drawPopup(d);
  drawNotif(d);
}

static inline void drawAlarmAlert(Adafruit_SSD1306& d) {
  bool flash = (millis() / 400) % 2;
  if (flash) d.fillScreen(SSD1306_WHITE);
  d.setTextColor(flash ? SSD1306_BLACK : SSD1306_WHITE);
  centerText(d, "ALARM!", 16, 3);
  centerText(d, "Press any key", 48, 1);
  d.setTextColor(SSD1306_WHITE);
}
