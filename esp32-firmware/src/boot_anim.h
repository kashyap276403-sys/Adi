#pragma once
// ECHO OS boot animation (about 2.7 s, 128x64 single colour):
//   1. orb and pulse rings   2. laser sweep with sparks   3. "ECHO" logo, "OS v1.x" and a loading pulse bar
//   then a short CRT-style collapse into a line and a dot. It draws NO eyes: when it returns the screen is
//   black and the normal loop() / render() takes over with the existing idle eyes.
// Everything is a function of time (millis since the start), so the speed does not depend on the I2C speed.
#include <Arduino.h>
#include <Adafruit_SSD1306.h>
#include <esp_task_wdt.h>
#include <math.h>
#include <string.h>
#include "config.h"

#define BOOT_T_ORB    800UL    // end of stage 1
#define BOOT_T_SWEEP  1450UL   // end of stage 2
#define BOOT_T_LOGO   2450UL   // end of stage 3
#define BOOT_T_END    2700UL   // end of the exit transition

static inline float bootClamp01(float x) { return x < 0.0f ? 0.0f : (x > 1.0f ? 1.0f : x); }
static inline float bootOutCubic(float x) { x = 1.0f - x; return 1.0f - x * x * x; }
static inline float bootInCubic(float x) { return x * x * x; }
static inline float bootOutQuad(float x) { return 1.0f - (1.0f - x) * (1.0f - x); }
static inline float bootInOut(float x) {
  if (x < 0.5f) return 4.0f * x * x * x;
  float y = -2.0f * x + 2.0f;
  return 1.0f - y * y * y / 2.0f;
}
static inline float bootOutBack(float x) {
  const float c1 = 1.70158f, c3 = c1 + 1.0f;
  float t = x - 1.0f;
  return 1.0f + c3 * t * t * t + c1 * t * t;
}
static inline uint32_t bootHash(uint32_t x) {
  x ^= x >> 16;
  x *= 0x7feb352dUL;
  x ^= x >> 15;
  x *= 0x846ca68bUL;
  x ^= x >> 16;
  return x;
}

// ---- stage 1: bright dot grows into an orb with a rotating dotted halo, two thin ripples run outward ----
static inline void bootStageOrb(Adafruit_SSD1306& d, uint32_t t) {
  const int cx = 64, cy = 32;
  float r;
  if (t < 120) r = (t / 60) % 2 ? 1.0f : 0.0f;                                  // a flickering dot
  else r = 1.0f + 8.0f * bootOutBack(bootClamp01((t - 120) / 520.0f));
  int ri = (int)(r + 0.5f);
  if (t >= 640) ri += ((t / 60) % 2) ? 1 : 0;                                   // settled orb pulses
  d.fillCircle(cx, cy, ri < 1 ? 1 : ri, SSD1306_WHITE);
  if (ri >= 6) d.drawCircle(cx, cy, ri - 3, SSD1306_BLACK);                     // dark inner ring = glassy core
  if (ri >= 4) d.fillCircle(cx, cy, 1, SSD1306_WHITE);
  if (t > 200) {                                                                  // rotating dotted halo
    float a0 = t * 0.006f;
    for (int k = 0; k < 14; k++) {
      float a = a0 + k * 0.4488f;
      d.drawPixel(cx + (int)(cosf(a) * (ri + 4) + 0.5f), cy + (int)(sinf(a) * (ri + 4) + 0.5f), SSD1306_WHITE);
    }
  }
  for (int i = 0; i < 2; i++) {                                                   // ripples
    float p = bootClamp01(((float)t - 80.0f - i * 190.0f) / 700.0f);
    if (p <= 0.0f || p >= 1.0f) continue;
    int rr = (int)(72.0f * bootOutCubic(p));
    if (rr > ri + 5) d.drawCircle(cx, cy, rr, SSD1306_WHITE);
  }
}

// ---- stage 2: the orb stretches into a laser line, a diagonal beam sweeps across, sparks fly off it ----
static inline int bootBeamX(float head, int y) { return (int)head + 14 - (y * 28) / 63; }

static inline void bootStageSweep(Adafruit_SSD1306& d, uint32_t s) {   // s = ms since the stage began
  const uint32_t stretch = 140, sweep = 510;
  if (s < stretch) {
    float p = bootOutCubic(s / (float)stretch);
    int half = (int)(64.0f * p);
    d.fillRect(64 - half, 31, half * 2 + 1, 3, SSD1306_WHITE);
    int r = (int)(9.0f * (1.0f - p));
    if (r > 0) d.fillCircle(64, 32, r, SSD1306_WHITE);
    return;
  }
  uint32_t u = s - stretch;
  float head = -22.0f + 172.0f * bootOutQuad(bootClamp01(u / (float)sweep));   // fast start, settles at the right edge
  // the laser line holds for a moment, then stays behind the beam as a dotted shimmer
  if (u < 90) d.fillRect(0, 31, 128, 3, SSD1306_WHITE);
  else for (int x = 0; x < 128 && x < (int)head; x += 2) d.drawPixel(x, 32, SSD1306_WHITE);
  // beam: three solid lines and three dotted trailing lines
  for (int w = 0; w < 3; w++)
    for (int y = 0; y < 64; y++) d.drawPixel(bootBeamX(head, y) + w, y, SSD1306_WHITE);
  for (int k = 1; k <= 3; k++)
    for (int y = 0; y < 64; y++)
      if (((y + k) & 1) == 0) d.drawPixel(bootBeamX(head, y) - 5 * k, y, SSD1306_WHITE);
  // sharp spark pixels
  for (uint32_t i = 0; i < 18; i++) {
    uint32_t h = bootHash(i * 7919UL + 13);
    uint32_t ts = (h % 1000) * (sweep - 80) / 1000;     // when this spark is born, relative to the sweep start
    if (u < ts || u > ts + 320) continue;
    uint32_t age = u - ts;
    int y = (int)(bootHash(i * 104729UL + 5) % 64);
    float headAt = -22.0f + 172.0f * bootOutQuad(bootClamp01(ts / (float)sweep));
    int ox = bootBeamX(headAt, y) + 1;
    int vx = (int)((h >> 8) % 9) - 4;                   // pixels per 60 ms
    int vy = (int)((h >> 16) % 7) - 3;
    if (vx == 0 && vy == 0) vx = 3;
    int px = ox + vx * (int)age / 60, py = y + vy * (int)age / 60;
    d.drawPixel(px, py, SSD1306_WHITE);
    if (age > 60) d.drawPixel(ox + vx * (int)(age - 50) / 60, y + vy * (int)(age - 50) / 60, SSD1306_WHITE);
  }
}

// ---- stage 3: E C H O slide in from four sides and lock, subtitle opens from the centre, loading pulse underneath ----
static inline void bootVersionText(char* out, size_t cap) {   // "OS v1.5" from FW_VERSION "1.5.0"
  const char* v = FW_VERSION;
  int dots = 0;
  size_t o = 0;
  o += (size_t)snprintf(out, cap, "OS v");
  for (; *v && o + 1 < cap; v++) {
    if (*v == '.' && ++dots == 2) break;
    out[o++] = *v;
  }
  out[o] = 0;
}

static inline void bootStageLogo(Adafruit_SSD1306& d, uint32_t s) {   // s = ms since the stage began
  static const char L[4] = {'E', 'C', 'H', 'O'};
  const int pitch = 22, x0 = 22, y0 = 10;
  d.setTextSize(3);
  d.setTextColor(SSD1306_WHITE);
  for (int i = 0; i < 4; i++) {
    int32_t start = i * 90;
    float p = bootClamp01(((int32_t)s - start) / 330.0f);
    if (p <= 0.0f) continue;
    float e = bootOutBack(p);
    int tx = x0 + i * pitch, ty = y0;
    int fx = tx, fy = ty;
    if (i == 0) fx = tx - 80;        // E from the left
    else if (i == 1) fy = ty - 44;   // C from above
    else if (i == 2) fy = ty + 56;   // H from below
    else fx = tx + 80;               // O from the right
    int x = fx + (int)((tx - fx) * e);
    int y = fy + (int)((ty - fy) * e);
    d.setCursor(x, y);
    d.print(L[i]);
    d.setCursor(x + 1, y);           // second pass, one pixel right: bold
    d.print(L[i]);
    if (p >= 1.0f) {                 // locked: a thin underline wipes in under the letter
      float q = bootClamp01(((int32_t)s - start - 330) / 90.0f);
      int w = (int)(18.0f * q);
      d.drawFastHLine(tx, y0 + 27, w, SSD1306_WHITE);
    }
  }
  // subtitle opens from the centre outwards
  char sub[12];
  bootVersionText(sub, sizeof(sub));
  int n = (int)strlen(sub);
  int tw = n * 6;
  float rp = bootClamp01(((int32_t)s - 480) / 280.0f);
  if (rp > 0.0f) {
    int reach = (int)((tw / 2 + 3) * rp);
    d.setTextSize(1);
    for (int i = 0; i < n; i++) {
      int cxChar = (128 - tw) / 2 + i * 6 + 3;
      int dist = cxChar - 64;
      if (dist < 0) dist = -dist;
      if (dist <= reach) {
        d.setCursor((128 - tw) / 2 + i * 6, 42);
        d.print(sub[i]);
      }
    }
  }
  // loading pulse bar: dotted track, fill, and a pulsing head
  const int bx = 26, bw = 76, by = 55;
  for (int x = 0; x < bw; x += 4) d.drawPixel(bx + x, by + 1, SSD1306_WHITE);
  int fill = (int)(bw * bootClamp01(s / 880.0f));
  if (fill > 0) {
    d.fillRect(bx, by, fill, 3, SSD1306_WHITE);
    int hh = ((s / 80) % 2) ? 7 : 5;
    d.fillRect(bx + fill - 2 > bx ? bx + fill - 2 : bx, by + 1 - hh / 2, 3, hh, SSD1306_WHITE);
  }
}

// ---- exit: the picture collapses into a bright line, the line shrinks to nothing ----
static inline void bootExit(Adafruit_SSD1306& d, const uint8_t* snap, uint32_t s) {
  uint8_t* buf = d.getBuffer();
  memset(buf, 0, 1024);
  float p = bootClamp01(s / (float)(BOOT_T_END - BOOT_T_LOGO));
  if (p < 0.7f) {
    float k = bootInCubic(p / 0.7f);
    float scale = 1.0f - 0.97f * k;                      // vertical scale 1 -> 0.03
    for (int y = 0; y < 64; y++) {
      int sy = 32 + (int)(((float)y - 32.0f) / scale);
      if (sy < 0 || sy > 63) continue;
      for (int x = 0; x < 128; x++)
        if (snap[x + (sy / 8) * 128] & (1 << (sy & 7))) buf[x + (y / 8) * 128] |= (1 << (y & 7));
    }
  } else {
    float k = bootInCubic((p - 0.7f) / 0.3f);
    int half = (int)(64.0f * (1.0f - k));
    if (half > 0) d.drawFastHLine(64 - half, 32, half * 2, SSD1306_WHITE);
    if (k > 0.85f) d.drawPixel(64, 32, SSD1306_WHITE);
  }
}

// One frame at time t (ms since the animation began). Frames must be asked for in increasing t.
static inline void bootFrame(Adafruit_SSD1306& d, uint32_t t) {
  static uint8_t snap[1024];
  static bool snapped = false;
  if (t < BOOT_T_LOGO) {
    d.clearDisplay();
    if (t < BOOT_T_ORB) bootStageOrb(d, t);
    else if (t < BOOT_T_SWEEP) bootStageSweep(d, t - BOOT_T_ORB);
    else bootStageLogo(d, t - BOOT_T_SWEEP);
    return;
  }
  if (!snapped) {   // freeze the finished logo and collapse that
    d.clearDisplay();
    bootStageLogo(d, BOOT_T_LOGO - BOOT_T_SWEEP + 400);
    memcpy(snap, d.getBuffer(), 1024);
    snapped = true;
  }
  bootExit(d, snap, t - BOOT_T_LOGO);
}

// Plays the whole animation, then leaves a black screen. Call it once in setup(), after display.begin() and before the
// existing eyes start (they start by themselves in loop() -> render()). Takes about 2.7 s, keeps the watchdog fed.
static inline void playEchoBootAnimation(Adafruit_SSD1306& d) {
  uint32_t t0 = millis();
  while (true) {
    uint32_t t = millis() - t0;
    if (t >= BOOT_T_END) break;
    bootFrame(d, t);
    d.display();
    esp_task_wdt_reset();
  }
  d.clearDisplay();
  d.display();
}
