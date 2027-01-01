#pragma once
// ECHO OS 1.6.0: the 15 emotions (ANGRY ... HAPPY). Spring-animated pill eyes, built row by row as bit masks so lid cuts keep
// smooth rounded corners. Everything draws into the Adafruit_SSD1306 buffer that faces.h hands in; nothing here clears
// or flushes the display. Select one with  EMO:<NAME>  (see proto.h), they are the moods MOOD_E_ANGRY .. MOOD_E_HAPPY.
#include <Arduino.h>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>
#include <math.h>
#include <string.h>

static Adafruit_SSD1306* emoDisp = nullptr;
#define EMO_D (*emoDisp)

enum EmoIdx : uint8_t {
  EMO_ANGRY, EMO_FRUSTRATED, EMO_UNIMPRESSED, EMO_SLEEPY, EMO_SUSPICIOUS, EMO_SQUINT, EMO_FURIOUS, EMO_FOCUSED,
  EMO_ANNOYED, EMO_SKEPTIC, EMO_SAD, EMO_WORRIED, EMO_SCARED, EMO_GLEE, EMO_HAPPY, EMO_COUNT
};
static const char* const EMO_NAMES[EMO_COUNT] = {
  "ANGRY", "FRUSTRATED", "UNIMPRESSED", "SLEEPY", "SUSPICIOUS", "SQUINT", "FURIOUS", "FOCUSED",
  "ANNOYED", "SKEPTIC", "SAD", "WORRIED", "SCARED", "GLEE", "HAPPY"
};

// Per-emotion eye pose. Every column is spring-animated towards its target.
//   W,H     eye size (pill)           LID   slant: >0 inner corner lowered (angry), <0 outer corner lowered (worried/sad)
//   TOP     flat upper lid in px      CUT   cheek arch cut from below (happy / glee)
//   GX,GY   gaze offset               DHR   right eye height delta       DYL/DYR  left / right eye vertical offset
//   PUP     black pupil radius (0 = solid eye)
enum { EP_W, EP_H, EP_LID, EP_TOP, EP_CUT, EP_GX, EP_GY, EP_DHR, EP_DYL, EP_DYR, EP_PUP, EP_N };
static const int8_t EMO_POSE[EMO_COUNT][EP_N] = {
  //  W   H  LID TOP CUT  GX  GY DHR DYL DYR PUP
  { 34, 28,  11,  0,  0,  0,  0,  0,  0,  0, 0 },   // ANGRY
  { 36, 22,   6,  0,  0,  0,  2,  0,  0,  0, 0 },   // FRUSTRATED
  { 36, 26,   0, 11,  0,  0,  2,  0,  0,  0, 0 },   // UNIMPRESSED
  { 36, 26,   0, 13,  0,  0,  4,  0,  0,  0, 0 },   // SLEEPY
  { 36, 26,   3,  6,  0,  7,  0,-12,  0,  2, 0 },   // SUSPICIOUS
  { 40, 13,   3,  0,  0,  0,  0,  0,  0,  0, 0 },   // SQUINT   (40x13 slits, lid = 3)
  { 38, 24,  15,  0,  0,  0,  0,  0,  0,  0, 0 },   // FURIOUS
  { 38, 26,   2,  0,  0,  0,  0,  0,  0,  0, 0 },   // FOCUSED
  { 36, 20,   5,  5,  0, -4,  0,  0,  0,  0, 0 },   // ANNOYED
  { 34, 28,   0,  0,  0,  4,  0,-10, -5,  2, 0 },   // SKEPTIC
  { 32, 28,  -8,  0,  0,  0,  4,  0,  0,  0, 0 },   // SAD
  { 34, 28, -11,  0,  0,  0,  0,  0,  0,  0, 0 },   // WORRIED  (34x28, lid = -11)
  { 36, 34,   0,  0,  0,  0,  0,  0,  0,  0, 3 },   // SCARED
  { 34, 28,   0,  0, 16,  0, -1,  0,  0,  0, 0 },   // GLEE
  { 34, 30,   0,  0,  8,  0,  0,  0,  0,  0, 0 },   // HAPPY
};

static float    emoCur[EP_N], emoVel[EP_N], emoTgt[EP_N];
static uint8_t  emo = EMO_ANGRY;

static inline int emoRound(float v) { return (int)(v < 0 ? v - 0.5f : v + 0.5f); }
static inline int emoTremor(uint32_t now, uint32_t period, uint32_t phase) {   // tiny deterministic jitter in -1..1
  static const int8_t T[8] = {0, 1, 0, -1, 1, 0, -1, 0};
  return T[((now + phase) / period) & 7];
}

// One eye, built row by row as a bit mask so every edge stays clean:
//   pill body (corner radius min(min(w,h)/2, 16)) -> flat upper lid -> slanted lid -> cheek arch -> corner softening.
// The softening pass removes single-pixel "teeth" at every convex corner, so lid cuts and flat lids end in smooth round
// corners instead of sharp jagged ones. Rows are uint64_t masks, so this costs almost nothing per frame.
static void emoDrawExpr(int cx, int cy, int w, int h, int lid, int top, int cut, int pup, bool left, int jx) {
  if (w < 4) w = 4;
  if (w > 62) w = 62;
  if (h < 2) h = 2;
  if (h > 62) h = 62;
  static uint64_t row[64 + 2];                                   // row[0] and row[h+1] stay empty (margins)
  static uint64_t pill[64 + 2];                                  // the plain pill (before any lid cut), used to protect its own arcs
  int r = (w < h ? w : h) / 2;                                  // corner radius min(min(w, h) / 2, 16)
  if (r > 16) r = 16;
  int x0 = cx - w / 2, y0 = cy - h / 2;
  int alid = lid < 0 ? -lid : lid;
  for (int j = 0; j < h + 2; j++) { row[j] = 0; pill[j] = 0; }
  for (int j = 0; j < h; j++) {
    if (j < top) continue;                                       // flat upper lid
    int a = 0, b = w - 1;
    int dy2 = 0;                                                 // distance into the rounded corner, in half pixels
    if (j < r) dy2 = 2 * (r - j) - 1; else if (j >= h - r) dy2 = 2 * (j - (h - r)) + 1;
    if (dy2 > 0) {
      int inset = r - (int)(sqrtf((float)(4 * r * r - dy2 * dy2)) * 0.5f + 0.5f);
      a += inset; b -= inset;
    }
    pill[j + 1] = (((uint64_t)1 << (b - a + 1)) - 1) << a;       // plain pill row (top lid not applied)
    if (alid > 0) {                              // slanted lid: keep only the part below the line
      int keep = ((2 * j + 1) * (w - 1)) / (2 * alid);           // how far the eye reaches from the high end of the lid
      if (keep < w - 1) {
        bool innerRight = left;                                  // the left eye's inner side is on its right
        bool lowAtRight = (lid > 0) ? innerRight : !innerRight;  // lid>0: inner corner is low, lid<0: outer corner is low
        if (lowAtRight) { if (b > keep) b = keep; }                   // low end of the lid is on the right: trim the right part
        else            { if (a < w - 1 - keep) a = w - 1 - keep; }
      }
    }
    if (a > b) continue;
    uint64_t m = (((uint64_t)1 << (b - a + 1)) - 1) << a;
    if (cut > 0) {                                               // cheek arch: carve a circle from below
      int R = w * 7 / 10;
      int dyc = j - (h + R - cut);
      if (dyc > -R && dyc < R) {
        int half = (int)(sqrtf((float)(R * R - dyc * dyc)) + 0.5f);
        int ca = w / 2 - half, cb = w / 2 + half;
        if (ca < 0) ca = 0;
        if (cb > w - 1) cb = w - 1;
        if (ca <= cb) m &= ~((((uint64_t)1 << (cb - ca + 1)) - 1) << ca);
      }
    }
    row[j + 1] = m;
  }
  uint64_t prot[64 + 2];                                          // corner pixels of the plain pill: its own round arcs, never touched
  for (int j = 1; j <= h; j++) {
    uint64_t m = pill[j], up = pill[j - 1], down = pill[j + 1], ln = m << 1, rn = m >> 1;
    prot[j] = ((~ln & ~up) | (~ln & ~down) | (~rn & ~up) | (~rn & ~down)) & m;
  }
  if (alid > 0 || top > 0 || cut > 0) {
    for (int pass = 0; pass < 2; pass++) {                       // soften the NEW convex corners made by lids / cheek arch
      uint64_t prev = 0;
      for (int j = 1; j <= h; j++) {
        uint64_t m = row[j], up = prev, down = row[j + 1];
        uint64_t ln = m << 1, rn = m >> 1;
        uint64_t corner = ((~ln & ~up) | (~ln & ~down) | (~rn & ~up) | (~rn & ~down)) & m;
        prev = m;
        row[j] = m & ~(corner & ~prot[j]);
      }
    }
  }
  {                                                              // remove stray spurs (pixels with fewer than 2 neighbours)
    uint64_t prev = 0;
    for (int j = 1; j <= h; j++) {
      uint64_t m = row[j], c = prev, d = row[j + 1], a = m << 1, b = m >> 1;
      uint64_t two = (a & b) | (a & c) | (a & d) | (b & c) | (b & d) | (c & d);
      prev = m;
      row[j] = m & two;
    }
  }
  for (int j = 0; j < h; j++) {                                  // blit as horizontal runs
    uint64_t m = row[j + 1];
    while (m) {
      int s0 = __builtin_ctzll(m);
      int run = __builtin_ctzll(~(m >> s0));
      EMO_D.drawFastHLine(x0 + s0, y0 + j, run, SSD1306_WHITE);
      m &= ~((((uint64_t)1 << run) - 1) << s0);
    }
  }
  if (pup > 0) EMO_D.fillCircle(cx + jx, cy, pup, SSD1306_BLACK);
}

// ---------- small drawing helpers for the face extras ----------
static void emoCurve(int cx, int yc, int halfW, int div, int thick) {    // div<0 smile (ends up), div>0 frown (ends down)
  for (int x = -halfW; x <= halfW; x++) EMO_D.drawFastVLine(cx + x, yc + (x * x) / div, thick, SSD1306_WHITE);
}
static void emoWavy(int cx, int y, int halfW, int amp, uint32_t now) {   // trembling "~"
  float ph = now * 0.012f;
  for (int x = -halfW; x <= halfW; x++) {
    int yy = y + emoRound(sinf(x * 0.55f + ph) * amp);
    EMO_D.drawPixel(cx + x, yy, SSD1306_WHITE);
    EMO_D.drawPixel(cx + x, yy + 1, SSD1306_WHITE);
  }
}
static void emoFlat(int cx, int y, int w) { EMO_D.fillRoundRect(cx - w / 2, y - 1, w, 3, 1, SSD1306_WHITE); }
static void emoSweat(int x, int y) {
  EMO_D.fillCircle(x, y + 3, 2, SSD1306_WHITE);
  EMO_D.fillTriangle(x - 2, y + 2, x + 2, y + 2, x, y - 3, SSD1306_WHITE);
}
static void emoSparkle(int x, int y, int s) {
  EMO_D.drawFastHLine(x - s, y, s * 2 + 1, SSD1306_WHITE);
  EMO_D.drawFastVLine(x, y - s, s * 2 + 1, SSD1306_WHITE);
  if (s > 2) {
    EMO_D.drawPixel(x - 1, y - 1, SSD1306_WHITE); EMO_D.drawPixel(x + 1, y - 1, SSD1306_WHITE);
    EMO_D.drawPixel(x - 1, y + 1, SSD1306_WHITE); EMO_D.drawPixel(x + 1, y + 1, SSD1306_WHITE);
  }
}
static void emoFlame(int x, int yb, int hgt, int lean) {
  EMO_D.fillTriangle(x - 3, yb, x + 3, yb, x + lean, yb - hgt, SSD1306_WHITE);
  EMO_D.fillTriangle(x - 1, yb - hgt / 2, x + 1, yb - hgt / 2, x + lean, yb - hgt - 2, SSD1306_WHITE);
}
static void emoAnger(int cx, int cy, int s) {
  for (int sx = -1; sx <= 1; sx += 2)
    for (int sy = -1; sy <= 1; sy += 2) {
      int px = cx + sx * s, py = cy + sy * s;
      EMO_D.drawFastHLine(sx > 0 ? px - 3 : px, py, 4, SSD1306_WHITE);
      EMO_D.drawFastVLine(px, sy > 0 ? py - 3 : py, 4, SSD1306_WHITE);
    }
}
static void emoZig(int cx, int y, int halfW, int amp) {
  int px = cx - halfW, py = y;
  for (int x = cx - halfW + 3; x <= cx + halfW; x += 3) {
    int ny = y + (((x - cx + halfW) / 3) & 1 ? amp : -amp);
    EMO_D.drawLine(px, py, x, ny, SSD1306_WHITE);
    EMO_D.drawLine(px, py + 1, x, ny + 1, SSD1306_WHITE);
    px = x; py = ny;
  }
}
static void emoHalfDisc(int cx, int y0, int r) {                              // open "D" mouth for GLEE
  for (int dy = 0; dy <= r; dy++) {
    int half = emoRound(sqrtf((float)(r * r - dy * dy)));
    EMO_D.drawFastHLine(cx - half, y0 + dy, half * 2 + 1, SSD1306_WHITE);
  }
}
static void emoLightning(int x, int y, int dx, int dy) {                      // jagged crack
  for (int i = 0; i < 4; i++) {
    int nx = x + dx * (3 + (i & 1) * 2), ny = y + dy * 4;
    EMO_D.drawLine(x, y, nx, ny, SSD1306_WHITE);
    x = nx; y = ny; dx = -dx;
  }
}

// ---------- extras drawn on top of the eyes ----------
static void emoExtras(uint32_t now) {
  switch (emo) {
    case EMO_ANGRY: {                                                       // flames, gritted teeth, pulsing anger mark
      int f = (int)((now / 70) & 3);
      for (int k = 0; k < 2; k++) {
        int hL = 6 + ((f + k) & 3) * 2, hR = 6 + ((f + k + 2) & 3) * 2;
        emoFlame(18 + k * 7, 12, hL, (k ? 1 : -1) * ((f & 1) ? 1 : -1));
        emoFlame(110 - k * 7, 12, hR, (k ? -1 : 1) * ((f & 1) ? 1 : -1));
      }
      EMO_D.drawRoundRect(46, 48, 36, 12, 2, SSD1306_WHITE);             // gritted teeth
      EMO_D.drawFastHLine(46, 54, 36, SSD1306_WHITE);
      for (int x = 52; x < 82; x += 6) EMO_D.drawFastVLine(x, 49, 10, SSD1306_WHITE);
      int pulse = (int)((now / 120) % 6); if (pulse > 3) pulse = 6 - pulse;
      emoAnger(64, 8, 3 + pulse);
      break;
    }
    case EMO_FRUSTRATED:
      emoZig(64, 54, 12, 2);
      EMO_D.drawLine(108, 6, 114, 12, SSD1306_WHITE);                    // scribble
      EMO_D.drawLine(114, 6, 108, 12, SSD1306_WHITE);
      break;
    case EMO_UNIMPRESSED:
      emoFlat(64, 54, 16);
      break;
    case EMO_SLEEPY: {
      for (int i = 0; i < 2; i++) {
        uint32_t ph = (now + i * 1300UL) % 2600UL;
        float p = ph / 2600.0f;
        EMO_D.setTextSize(i ? 2 : 1);
        EMO_D.setTextColor(SSD1306_WHITE);
        EMO_D.setCursor(108 + (int)(p * 8), 16 - (int)(p * 16));
        EMO_D.print('z');
      }
      int r = 2 + (int)((now / 700) & 1);                                  // slow breathing mouth
      EMO_D.drawCircle(64, 54, r, SSD1306_WHITE);
      break;
    }
    case EMO_SUSPICIOUS:
      EMO_D.drawLine(54, 56, 74, 53, SSD1306_WHITE);
      EMO_D.drawLine(54, 57, 74, 54, SSD1306_WHITE);
      break;
    case EMO_SQUINT:
      EMO_D.fillRoundRect(54, 53, 20, 3, 1, SSD1306_WHITE);              // clean straight focus line
      break;
    case EMO_FURIOUS: {
      for (int i = 0; i < 2; i++) {                                        // roaring shockwaves
        int rr = 52 + (int)(((now / 14) + i * 12) % 26);
        if ((((now / 60) + i) & 1) == 0) EMO_D.drawCircle(64, 32, rr, SSD1306_WHITE);
      }
      if ((now / 90) % 3 != 0) {                                           // lightning cracks, flickering
        emoLightning(8, 0, 1, 1);  emoLightning(118, 0, -1, 1);
        emoLightning(10, 63, 1, -1); emoLightning(120, 63, -1, -1);
      }
      EMO_D.drawFastHLine(46, 50, 36, SSD1306_WHITE);                    // fanged snarl
      for (int x = 46; x < 82; x += 6) EMO_D.fillTriangle(x, 50, x + 3, 50, x + 1, 54, SSD1306_WHITE);
      EMO_D.fillTriangle(50, 50, 57, 50, 53, 60, SSD1306_WHITE);         // big fangs
      EMO_D.fillTriangle(71, 50, 78, 50, 74, 60, SSD1306_WHITE);
      emoAnger(64, 6, 3 + (int)((now / 80) & 1));
      break;
    }
    case EMO_FOCUSED: {
      for (int sx = 0; sx < 2; sx++)                                       // corner brackets
        for (int sy = 0; sy < 2; sy++) {
          int x = sx ? 121 : 3, y = sy ? 59 : 3;
          EMO_D.drawFastHLine(sx ? x - 5 : x, y, 6, SSD1306_WHITE);
          EMO_D.drawFastVLine(x, sy ? y - 5 : y, 6, SSD1306_WHITE);
        }
      emoFlat(64, 54, 10);
      break;
    }
    case EMO_ANNOYED:
      EMO_D.drawLine(54, 56, 74, 53, SSD1306_WHITE);
      EMO_D.drawLine(54, 57, 74, 54, SSD1306_WHITE);
      emoSweat(112, 8 + (int)((now / 120) % 3));
      break;
    case EMO_SKEPTIC:
      EMO_D.drawLine(52, 56, 66, 55, SSD1306_WHITE);
      EMO_D.drawLine(66, 55, 76, 51, SSD1306_WHITE);
      EMO_D.setTextSize(1); EMO_D.setTextColor(SSD1306_WHITE);
      EMO_D.setCursor(114, 2 + (int)((now / 300) & 1)); EMO_D.print('?');
      break;
    case EMO_SAD: {
      int ty = 38 + (int)((now / 40) % 24);                                // tear falls from the left eye
      emoSweat(30, ty);
      emoCurve(64, 52, 10, 14, 2);
      break;
    }
    case EMO_WORRIED: {
      uint32_t ph = now % 1500UL;                                          // sweat drop at the right temple
      emoSweat(113, 10 + (int)(ph * 26 / 1500));
      emoWavy(64, 54, 12, 2, now);                                       // trembling ~ mouth
      break;
    }
    case EMO_SCARED:
      emoSweat(8,   12 + (int)((now / 50) % 30));
      emoSweat(119, 20 + (int)((now / 60) % 30));
      EMO_D.drawRoundRect(56 + emoTremor(now, 30, 0), 50, 16, 10, 4, SSD1306_WHITE);
      break;
    case EMO_GLEE: {
      int s = 1 + (int)((now / 160) % 4); if (s > 3) s = 2;
      emoSparkle(10, 10, s);
      emoSparkle(118, 14, 4 - s > 0 ? 4 - s : 1);
      emoHalfDisc(64, 47, 9);
      break;
    }
    case EMO_HAPPY:
      emoCurve(64, 58, 12, -18, 3);
      break;
  }
}


static int8_t   emoLast = -1;        // emotion that was drawn last (-1: another mood was on screen)
static uint32_t emoStepAt = 0;

static inline void emoRetarget(uint8_t i) {
  emo = i;
  for (int k = 0; k < EP_N; k++) emoTgt[k] = EMO_POSE[i][k];
}

// Draws emotion idx (0..EMO_COUNT-1). Springs advance in fixed 33 ms steps, so the speed does not depend on the frame rate.
static inline void emoDraw(Adafruit_SSD1306& d, uint8_t idx, uint32_t now) {
  emoDisp = &d;
  if (idx >= EMO_COUNT) idx = 0;
  if (emoLast < 0) {                                   // coming from another mood: eyes start closed and spring open
    emo = idx;
    for (int k = 0; k < EP_N; k++) { emoCur[k] = EMO_POSE[idx][k]; emoVel[k] = 0; }
    emoCur[EP_H] = 1; emoCur[EP_TOP] = 0; emoCur[EP_CUT] = 0; emoCur[EP_PUP] = 0;
    emoStepAt = now;
  }
  if ((int8_t)idx != emoLast) emoRetarget(idx);
  emoLast = (int8_t)idx;
  int steps = (int)((now - emoStepAt) / 33UL);
  if (steps > 4) steps = 4;
  emoStepAt += (uint32_t)steps * 33UL;
  if (emoStepAt + 200 < now) emoStepAt = now;
  for (int s = 0; s < steps; s++)
    for (int k = 0; k < EP_N; k++) {
      emoVel[k] = emoVel[k] * 0.62f + (emoTgt[k] - emoCur[k]) * 0.28f;
      emoCur[k] += emoVel[k];
    }
  // natural periodic blink
  float bl = 1.0f;
  uint32_t ph = now % 3200UL;
  if (ph < 120) bl = 0.08f + 0.92f * (fabsf((float)ph - 60.0f) / 60.0f);

  int jx = 0, jy = 0;                                  // per-emotion micro movement
  switch (emo) {
    case EMO_WORRIED:    jx = emoTremor(now, 45, 0);  jy = emoTremor(now, 55, 3);  break;
    case EMO_SCARED:     jx = emoTremor(now, 30, 0);  jy = emoTremor(now, 40, 5);  break;
    case EMO_FURIOUS:    jx = 2 * emoTremor(now, 35, 0); jy = emoTremor(now, 45, 2); break;
    case EMO_FRUSTRATED: jx = emoTremor(now, 120, 0); break;
    case EMO_SQUINT:     jy = emoRound(sinf(now * 0.004f) * 1.2f);             break;
    case EMO_SLEEPY:     jy = emoRound(sinf(now * 0.003f) * 1.5f);             break;
    default: break;
  }
  int w   = emoRound(emoCur[EP_W]), h = emoRound(emoCur[EP_H]);
  int lid = emoRound(emoCur[EP_LID]), top = emoRound(emoCur[EP_TOP]), cut = emoRound(emoCur[EP_CUT]);
  int gx  = emoRound(emoCur[EP_GX]) + jx, gy = emoRound(emoCur[EP_GY]) + jy;
  int hR  = h + emoRound(emoCur[EP_DHR]);
  int dyL = emoRound(emoCur[EP_DYL]), dyR = emoRound(emoCur[EP_DYR]);
  int pup = emoRound(emoCur[EP_PUP]);
  if (hR < 2) hR = 2;
  int hLb = emoRound(h * bl), hRb = emoRound(hR * bl);
  emoDrawExpr(40 + gx, 26 + gy + dyL, w, hLb, lid, top, cut, pup, true,  jx);
  emoDrawExpr(88 + gx, 26 + gy + dyR, w, hRb, lid, top, cut, pup, false, jx);
  emoExtras(now);
}

static inline void emoLeave() { emoLast = -1; }        // another mood is on screen now
static inline int emoFind(const char* name) {          // -1 if unknown (case-insensitive)
  for (int i = 0; i < EMO_COUNT; i++) if (strcasecmp(name, EMO_NAMES[i]) == 0) return i;
  return -1;
}
#undef EMO_D
