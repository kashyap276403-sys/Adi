#pragma once
// ECHO OS 1.4.0: music mode. The phone sends the current track (MUS:PLAY:<title>|<artist>), the pet draws a
// scrolling title, a bouncing 8-bar equalizer with falling peak dots and a status line on the OLED.
// The bars are simulated (a beat-like pattern) unless the app sends real levels with MUS:BARS, so they react
// to the rhythm of the song only in a loose, "looks like music" way. This is not a spectrum analyser.
//
// Included from menu.h before pages.h. Commands are parsed in proto.h, keys are handled in main.cpp.
#include <Arduino.h>
#include <Adafruit_SSD1306.h>
#include "config.h"

#define MUS_TITLE_MAX   48
#define MUS_ARTIST_MAX  32
#define MUS_BARS        8
#define MUS_SEGS        9            // lit segments per bar, 4 px each (3 px + 1 px gap)
#define MUS_EXT_MS      1500UL       // real levels count as fresh for this long
#define MUS_PAUSE_EXIT_MS 300000UL   // paused this long: back to the eyes

struct MusicState {
  bool on = false;
  bool playing = false;
  char title[MUS_TITLE_MAX + 1] = "";
  char artist[MUS_ARTIST_MAX + 1] = "";
  uint32_t startedAt = 0;            // marquee restarts when the track changes
  uint32_t pausedAt = 0;
  // equalizer
  float lvl[MUS_BARS] = {0};
  float tgt[MUS_BARS] = {0};
  float peak[MUS_BARS] = {0};
  uint8_t hold[MUS_BARS] = {0};
  uint8_t ext[MUS_BARS] = {0};
  uint32_t extAt = 0;
  uint32_t beatAt = 0;
  uint32_t tickAt = 0;
};
static MusicState M;

// Copies printable ASCII only (the OLED font has nothing else): anything else becomes '?', runs collapse, ends are trimmed.
static inline void musicClean(char* dst, size_t cap, const char* src, size_t n) {
  size_t o = 0;
  bool lastQ = false;
  for (size_t i = 0; i < n && src[i] && o + 1 < cap; i++) {
    uint8_t c = (uint8_t)src[i];
    if (c == '\t') c = ' ';
    if (c < 0x20 || c == 0x7F) continue;
    if (c >= 0x80) {
      if (!lastQ) dst[o++] = '?';
      lastQ = true;
      continue;
    }
    lastQ = false;
    if (c == ' ' && (o == 0 || dst[o - 1] == ' ')) continue;   // no leading or double spaces
    dst[o++] = (char)c;
  }
  while (o && dst[o - 1] == ' ') o--;
  dst[o] = 0;
}

static inline void musicResetBars() {
  for (int i = 0; i < MUS_BARS; i++) {
    M.lvl[i] = M.tgt[i] = M.peak[i] = 0;
    M.hold[i] = 0;
  }
  M.beatAt = 0;
}

// arg = "<title>|<artist>" (artist optional). Starts music mode or updates the track.
static inline void musicPlay(const char* arg, uint32_t now) {
  bool wasOn = M.on;
  char nt[MUS_TITLE_MAX + 1] = "", na[MUS_ARTIST_MAX + 1] = "";
  if (arg && *arg) {
    const char* bar = strchr(arg, '|');
    size_t tl = bar ? (size_t)(bar - arg) : strlen(arg);
    musicClean(nt, sizeof(nt), arg, tl);
    if (bar) musicClean(na, sizeof(na), bar + 1, strlen(bar + 1));
  }
  if (arg && *arg) {
    if (strcmp(nt, M.title) != 0 || strcmp(na, M.artist) != 0) M.startedAt = now;   // new track: marquee from the start
    strcpy(M.title, nt);
    strcpy(M.artist, na);
  } else if (!wasOn) {
    M.title[0] = M.artist[0] = 0;
    M.startedAt = now;
  }
  if (!wasOn) {
    musicResetBars();
    M.startedAt = now;
  }
  M.on = true;
  M.playing = true;
  M.pausedAt = 0;
  if (G.mood == MOOD_SLEEP) G.mood = MOOD_IDLE;   // the face was asleep and dimmed: show the music at full brightness
  G.lastActivity = now;
}

static inline void musicPause(uint32_t now) {
  if (!M.on) return;
  M.playing = false;
  M.pausedAt = now ? now : 1;
}

static inline void musicStop() {
  M.on = false;
  M.playing = false;
  M.pausedAt = 0;
}

// MUS:BARS values, 0..100, up to 8 of them (missing ones count as 0)
static inline void musicBars(const char* list, uint32_t now) {
  uint8_t v[MUS_BARS] = {0};
  int n = 0;
  const char* p = list;
  while (*p && n < MUS_BARS) {
    char* end;
    long x = strtol(p, &end, 10);
    if (end == p) break;
    v[n++] = (uint8_t)(x < 0 ? 0 : (x > 100 ? 100 : x));
    p = end;
    while (*p == ',' || *p == ' ') p++;
  }
  if (n == 0) return;
  memcpy(M.ext, v, sizeof(v));
  M.extAt = now ? now : 1;
}

static inline float musicRand(int lo, int hi) { return (float)random(lo, hi + 1); }

// Called once per drawn frame (about 20 per second).
static inline void musicTick(uint32_t now) {
  if (!M.on) return;
  if (!M.playing && M.pausedAt && now - M.pausedAt >= MUS_PAUSE_EXIT_MS) {
    musicStop();
    return;
  }
  bool fresh = M.extAt && now - M.extAt < MUS_EXT_MS;
  if (!M.playing) {
    for (int i = 0; i < MUS_BARS; i++) M.tgt[i] = 3;
  } else if (fresh) {
    for (int i = 0; i < MUS_BARS; i++) M.tgt[i] = M.ext[i];
  } else {
    if ((int32_t)(now - M.beatAt) >= 0) {   // a "kick": about 120 to 160 beats per minute
      M.beatAt = now + 380 + (uint32_t)random(0, 120);
      for (int i = 0; i < MUS_BARS; i++) {
        if (i < 2) M.tgt[i] = musicRand(72, 100);          // bass
        else if (i < 5) M.tgt[i] = musicRand(42, 85);      // mids
        else M.tgt[i] = musicRand(22, 62);                 // highs
      }
    } else {
      for (int i = 0; i < MUS_BARS; i++) {
        M.tgt[i] *= 0.84f;                                 // fall between beats
        if (i >= 2 && random(0, 100) < 11) M.tgt[i] += musicRand(14, 34);   // hi-hat like flicker
        if (M.tgt[i] > 100) M.tgt[i] = 100;
      }
    }
  }
  for (int i = 0; i < MUS_BARS; i++) {
    float d = M.tgt[i] - M.lvl[i];
    M.lvl[i] += d * (d > 0 ? 0.6f : 0.25f);               // quick attack, slower decay
    if (M.lvl[i] < 0) M.lvl[i] = 0;
    if (M.lvl[i] >= M.peak[i]) {
      M.peak[i] = M.lvl[i];
      M.hold[i] = 6;                                       // peak dot waits, then falls
    } else if (M.hold[i]) {
      M.hold[i]--;
    } else {
      M.peak[i] -= 1.7f;
      if (M.peak[i] < M.lvl[i]) M.peak[i] = M.lvl[i];
    }
  }
}

// Draws text that scrolls inside the window x0..127 on one text line (size 1). Whatever sticks out on the left is wiped,
// so draw the left-hand items afterwards.
static inline void musicMarquee(Adafruit_SSD1306& d, const char* text, int x0, int y, uint32_t now) {
  int len = (int)strlen(text);
  int w = len * 6;
  int win = 128 - x0;
  d.setTextSize(1);
  d.setTextColor(SSD1306_WHITE);
  if (w <= win) {
    d.setCursor(x0, y);
    d.print(text);
    return;
  }
  uint32_t t = now - M.startedAt;
  int loop = w + 24;
  int off = 0;
  if (t > 1200) off = (int)(((t - 1200) * 28UL / 1000UL) % (uint32_t)loop);   // 1.2 s pause, then 28 px per second
  d.setCursor(x0 - off, y);
  d.print(text);
  d.setCursor(x0 - off + loop, y);
  d.print(text);
  d.fillRect(0, y - 1, x0, 10, SSD1306_BLACK);
}

static inline void musicNoteIcon(Adafruit_SSD1306& d) {
  d.fillCircle(3, 8, 2, SSD1306_WHITE);
  d.drawFastVLine(5, 1, 8, SSD1306_WHITE);
  d.drawLine(5, 1, 8, 3, SSD1306_WHITE);
  d.drawLine(5, 2, 8, 4, SSD1306_WHITE);
}

static inline void drawMusic(Adafruit_SSD1306& d) {
  uint32_t now = millis();
  musicTick(now);
  if (!M.on) return;

  // top: note icon and the title
  musicMarquee(d, M.title[0] ? M.title : "Unknown track", 12, 2, now);
  d.fillRect(0, 0, 12, 12, SSD1306_BLACK);
  musicNoteIcon(d);
  d.drawFastHLine(0, 12, 128, SSD1306_WHITE);

  // middle: 8 segmented bars and peak dots
  const int base = 50;   // bottom edge of the bars
  const int x0 = 6, pitch = 15, bw = 11;
  for (int i = 0; i < MUS_BARS; i++) {
    int x = x0 + i * pitch;
    int lit = (int)(M.lvl[i] * MUS_SEGS / 100.0f + 0.5f);
    if (lit < 1) lit = 1;                                   // always a floor segment
    if (lit > MUS_SEGS) lit = MUS_SEGS;
    for (int s = 0; s < lit; s++) d.fillRect(x, base - 4 * (s + 1) + 1, bw, 3, SSD1306_WHITE);
    int pk = (int)(M.peak[i] * MUS_SEGS / 100.0f + 0.5f);
    if (pk > MUS_SEGS) pk = MUS_SEGS;
    if (pk > lit) d.drawFastHLine(x, base - 4 * pk + 1, bw, SSD1306_WHITE);   // falling peak dot
  }
  d.drawFastHLine(0, 52, 128, SSD1306_WHITE);

  // bottom: artist (scrolls if long) and the status
  if (M.artist[0]) musicMarquee(d, M.artist, 58, 55, now);
  d.fillRect(0, 54, 57, 10, SSD1306_BLACK);
  if (M.playing) {
    d.fillTriangle(1, 55, 1, 62, 7, 58, SSD1306_WHITE);
    d.setCursor(11, 55);
    d.print("PLAYING");
  } else {
    d.fillRect(1, 55, 2, 8, SSD1306_WHITE);
    d.fillRect(5, 55, 2, 8, SSD1306_WHITE);
    d.setCursor(11, 55);
    d.print("PAUSED");
  }
}
