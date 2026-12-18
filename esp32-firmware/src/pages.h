#pragma once
// Home pages (FW 1.2.0): 0 eyes, 1 desk clock, 2 pomodoro, 3 notes. Included by menu.h right before drawScreen().
#include <Adafruit_SSD1306.h>
#include <LittleFS.h>
#include <Preferences.h>
#include "config.h"
#include "faces.h"

#define PAGE_COUNT       4
#define POMODORO_MIN     25
#define NOTE_MAX_BYTES   4096
#define NOTE_MAX_LINES   256
#define NOTE_COLS        20
#define NOTE_ROWS        5
#define NOTE_MAX_FILES   8

static inline void pageSet(uint8_t p) {
  G.homePage = p % PAGE_COUNT;
  G.pageShownAt = millis();
  if (G.homePage == 3) G.notesDirty = true;   // pick up files added from the app
}
static inline void pageNext() { pageSet(G.homePage + 1); }

// ---------- schedule persistence (night sleep, morning wake) ----------
static inline void schedLoad() {
  Preferences p;
  if (!p.begin("echo", true)) return;
  G.schedSleepMin = p.getShort("ss", -1);
  G.schedWakeMin = p.getShort("sw", -1);
  p.end();
}
static inline void schedSave() {
  Preferences p;
  if (!p.begin("echo", false)) return;
  p.putShort("ss", G.schedSleepMin);
  p.putShort("sw", G.schedWakeMin);
  p.end();
}

// ---------- notes (LittleFS *.txt) ----------
static char noteBuf[NOTE_MAX_BYTES + 1];
static uint16_t noteLineOff[NOTE_MAX_LINES];
static uint8_t noteLineLen[NOTE_MAX_LINES];
static uint16_t noteLines = 0, noteTop = 0;
static int noteCount = 0, noteIdx = 0, noteLoaded = -1;
static char noteNames[NOTE_MAX_FILES][28];

static void notesScan() {
  noteCount = 0;
  noteLoaded = -1;
  if (LittleFS.totalBytes() == 0) return;
  File root = LittleFS.open("/");
  if (!root || !root.isDirectory()) return;
  for (File f = root.openNextFile(); f && noteCount < NOTE_MAX_FILES; f = root.openNextFile()) {
    if (f.isDirectory()) continue;
    const char* n = f.name();
    if (n[0] == '/') n++;
    size_t L = strlen(n);
    if (L < 5 || L >= sizeof(noteNames[0]) || n[0] == '.') continue;
    if (strcasecmp(n + L - 4, ".txt") != 0) continue;
    strncpy(noteNames[noteCount], n, sizeof(noteNames[0]) - 1);
    noteNames[noteCount][sizeof(noteNames[0]) - 1] = '\0';
    noteCount++;
  }
}

static void notesWrap(size_t n) {
  noteLines = 0;
  size_t i = 0;
  while (i < n && noteLines < NOTE_MAX_LINES) {
    size_t start = i, lastSpace = start, j = i;
    int col = 0;
    while (j < n && noteBuf[j] != '\n' && col < NOTE_COLS) {
      if (noteBuf[j] == ' ') lastSpace = j;
      j++;
      col++;
    }
    size_t end = j;
    if (j < n && noteBuf[j] != '\n' && noteBuf[j] != ' ' && lastSpace > start) end = lastSpace;   // do not split a word
    noteLineOff[noteLines] = (uint16_t)start;
    noteLineLen[noteLines] = (uint8_t)(end - start);
    noteLines++;
    i = end;
    if (i < n && (noteBuf[i] == '\n' || noteBuf[i] == ' ')) i++;
  }
}

static void notesLoad(int idx) {
  noteLoaded = idx;
  noteTop = 0;
  noteLines = 0;
  if (idx < 0 || idx >= noteCount) return;
  char path[34];
  snprintf(path, sizeof(path), "/%s", noteNames[idx]);
  File f = LittleFS.open(path, "r");
  if (!f) return;
  size_t n = f.read((uint8_t*)noteBuf, NOTE_MAX_BYTES);
  f.close();
  size_t w = 0;
  for (size_t i = 0; i < n; i++) {   // plain printable ASCII only
    char c = noteBuf[i];
    if (c == '\r') continue;
    if (c == '\t') c = ' ';
    if (c != '\n' && ((uint8_t)c < 0x20 || (uint8_t)c > 0x7E)) c = '?';
    noteBuf[w++] = c;
  }
  noteBuf[w] = '\0';
  notesWrap(w);
}

static void notesEnsure() {
  if (G.notesDirty) {
    G.notesDirty = false;
    notesScan();
    if (noteIdx >= noteCount) noteIdx = 0;
  }
  if (noteLoaded != noteIdx) notesLoad(noteIdx);
}

static inline void notesScroll(bool forward) {
  notesEnsure();
  if (noteCount == 0) return;
  if (forward) {
    if (noteTop + NOTE_ROWS >= noteLines) {   // end of this note: next note
      noteIdx = (noteIdx + 1) % noteCount;
      notesLoad(noteIdx);
    } else noteTop += NOTE_ROWS;
  } else {
    if (noteTop == 0) {
      noteIdx = (noteIdx + noteCount - 1) % noteCount;
      notesLoad(noteIdx);
      noteTop = noteLines > NOTE_ROWS ? ((noteLines - 1) / NOTE_ROWS) * NOTE_ROWS : 0;
    } else noteTop = noteTop > NOTE_ROWS ? noteTop - NOTE_ROWS : 0;
  }
}

static void drawPageNotes(Adafruit_SSD1306& d) {
  notesEnsure();
  d.setTextSize(1);
  if (noteCount == 0) {
    title(d, "NOTES");
    centerText(d, "NO NOTES YET", 20, 1);
    centerText(d, "Add them from the", 36, 1);
    centerText(d, "app: Storage tab", 46, 1);
    return;
  }
  char head[22];
  strncpy(head, noteNames[noteIdx], sizeof(head) - 1);
  head[sizeof(head) - 1] = '\0';
  size_t L = strlen(head);
  if (L > 4) head[L - 4] = '\0';   // drop .txt
  head[14] = '\0';
  d.setCursor(0, 0);
  d.print(head);
  char pg[16];
  int pages = noteLines ? (noteLines + NOTE_ROWS - 1) / NOTE_ROWS : 1;
  snprintf(pg, sizeof(pg), "%d/%d p%d/%d", noteIdx + 1, noteCount, (int)(noteTop / NOTE_ROWS) + 1, pages);
  d.setCursor(SCREEN_W - (int)strlen(pg) * 6, 0);
  d.print(pg);
  d.drawFastHLine(0, 9, SCREEN_W, SSD1306_WHITE);
  for (int r = 0; r < NOTE_ROWS && noteTop + r < noteLines; r++) {
    char row[NOTE_COLS + 1];
    uint16_t li = noteTop + r;
    memcpy(row, noteBuf + noteLineOff[li], noteLineLen[li]);
    row[noteLineLen[li]] = '\0';
    d.setCursor(0, 12 + r * 10);
    d.print(row);
  }
  if (noteLines > NOTE_ROWS) {   // scroll bar on the right edge
    int h = 52 * NOTE_ROWS / noteLines;
    if (h < 4) h = 4;
    int y = 11 + (52 - h) * noteTop / (noteLines - NOTE_ROWS);
    d.drawFastVLine(127, 11, 52, SSD1306_WHITE);
    d.fillRect(126, y, 2, h, SSD1306_WHITE);
  }
}

// ---------- clock page ----------
static void drawBleIcon(Adafruit_SSD1306& d, int x, int y, bool on) {
  d.drawLine(x + 4, y, x + 4, y + 12, SSD1306_WHITE);
  d.drawLine(x + 4, y, x + 8, y + 3, SSD1306_WHITE);
  d.drawLine(x + 8, y + 3, x, y + 9, SSD1306_WHITE);
  d.drawLine(x + 4, y + 12, x + 8, y + 9, SSD1306_WHITE);
  d.drawLine(x + 8, y + 9, x, y + 3, SSD1306_WHITE);
  if (!on) d.drawLine(x - 2, y + 13, x + 10, y - 1, SSD1306_WHITE);   // slash = not connected
}

static void drawPageClock(Adafruit_SSD1306& d) {
  static const char* const DAYS[] = {"SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT"};
  static const char* const MONS[] = {"JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC"};
  LocalTime t;
  bool ok = localTime(t);
  char b[16];
  if (ok) {
    int hh = t.h;
    if (!G.use24h) {
      hh = t.h % 12;
      if (hh == 0) hh = 12;
    }
    bool colon = (t.s % 2) == 0;
    snprintf(b, sizeof(b), "%02d%c%02d", hh, colon ? ':' : ' ', t.m);
  } else {
    snprintf(b, sizeof(b), "--:--");
  }
  d.setTextSize(4);
  d.setCursor(4, 4);
  d.print(b);
  d.setTextSize(1);
  d.setCursor(0, 41);
  if (ok) {
    snprintf(b, sizeof(b), "%s %d %s", DAYS[t.wday], t.day, MONS[t.mon]);
    d.print(b);
    if (!G.use24h) {
      d.setCursor(SCREEN_W - 12, 41);
      d.print(t.h < 12 ? "AM" : "PM");
    }
  } else {
    d.print("Open the app to set");
  }
  d.setCursor(0, 54);
  if (G.batteryPct < 0) d.print("BAT n/a");
  else {
    snprintf(b, sizeof(b), "BAT %d%% %.2fV", G.batteryPct, G.voltage);
    d.print(b);
  }
  drawBleIcon(d, SCREEN_W - 12, 50, G.bleLink);
}

// ---------- pomodoro page ----------
static void drawPagePomo(Adafruit_SSD1306& d) {
  char b[24];
  uint32_t presetMin = G.timerPresetMs / 60000UL;
  snprintf(b, sizeof(b), "POMODORO %um", (unsigned)presetMin);
  title(d, b);
  uint32_t s = (G.timerLeftMs + 999) / 1000;
  snprintf(b, sizeof(b), "%02u:%02u", (unsigned)(s / 60), (unsigned)(s % 60));
  centerText(d, b, 14, 3);
  int w = 116;
  d.drawRect(6, 42, w + 4, 8, SSD1306_WHITE);
  uint32_t done = G.timerPresetMs > G.timerLeftMs ? G.timerPresetMs - G.timerLeftMs : 0;
  int fill = G.timerPresetMs ? (int)((uint64_t)done * w / G.timerPresetMs) : 0;
  d.fillRect(8, 44, fill, 4, SSD1306_WHITE);
  const char* hint = G.timerRunning ? "FOCUS  SEL=Pause" : (G.timerLeftMs == G.timerPresetMs ? "SEL=Start  x2=Reset" : "PAUSED SEL=Go x2=Rst");
  centerText(d, hint, 54, 1);
}

// ---------- dispatcher ----------
static void drawPageDots(Adafruit_SSD1306& d) {
  if (millis() - G.pageShownAt > 1600 || millis() < G.popupUntil) return;
  for (int i = 0; i < PAGE_COUNT; i++) {
    int x = 64 - (PAGE_COUNT * 8) / 2 + 2 + i * 8;
    if (i == G.homePage) d.fillCircle(x, 61, 2, SSD1306_WHITE);
    else d.drawCircle(x, 61, 2, SSD1306_WHITE);
  }
}

static void drawHomePage(Adafruit_SSD1306& d) {
  if (M.on) {   // music mode takes the whole home screen, on every page
    drawMusic(d);
    drawPopup(d);
    drawNotif(d);
    return;
  }
  switch (G.homePage) {
    case 1:
      drawPageClock(d);
      if (G.lowBatt && (millis() / 500) % 2) d.drawRect(0, 0, SCREEN_W, SCREEN_H, SSD1306_WHITE);   // blink the frame when low
      drawPopup(d);
      drawNotif(d);
      break;
    case 2:
      drawPagePomo(d);
      drawPopup(d);
      drawNotif(d);
      break;
    case 3:
      drawPageNotes(d);
      drawPopup(d);
      drawNotif(d);
      break;
    default:
      drawHome(d);   // eyes, includes popup and banner
      break;
  }
  drawPageDots(d);
}
