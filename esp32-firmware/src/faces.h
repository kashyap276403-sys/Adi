#pragma once
#include <initializer_list>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>
#include "config.h"
#include "emotions.h"

static const int EYE_LX = 38;
static const int EYE_RX = 90;
static const int EYE_Y  = 32;
static const int EYE_W  = 28;
static const int EYE_H  = 30;

struct FaceAnim {
  float gazeX = 0, gazeY = 0;
  int targetX = 0, targetY = 0;
  uint32_t nextLook = 0;
  uint32_t nextBlink = 2000;
  uint32_t blinkStart = 0;
};
static FaceAnim anim;

static inline void thickLine(Adafruit_SSD1306& d, int x0, int y0, int x1, int y1) {
  for (int o = -1; o <= 1; o++) d.drawLine(x0, y0 + o, x1, y1 + o, SSD1306_WHITE);
}

static inline void drawHeart(Adafruit_SSD1306& d, int x, int y) {
  d.fillCircle(x - 2, y, 2, SSD1306_WHITE);
  d.fillCircle(x + 2, y, 2, SSD1306_WHITE);
  d.fillTriangle(x - 4, y + 1, x + 4, y + 1, x, y + 6, SSD1306_WHITE);
}

static inline void drawStar(Adafruit_SSD1306& d, int x, int y) {
  d.drawLine(x - 3, y, x + 3, y, SSD1306_WHITE);
  d.drawLine(x, y - 3, x, y + 3, SSD1306_WHITE);
  d.drawPixel(x - 2, y - 2, SSD1306_WHITE);
  d.drawPixel(x + 2, y + 2, SSD1306_WHITE);
}

static inline void drawNote(Adafruit_SSD1306& d, int x, int y) {
  d.fillCircle(x, y + 8, 2, SSD1306_WHITE);
  d.drawFastVLine(x + 2, y, 9, SSD1306_WHITE);
  d.drawLine(x + 2, y, x + 6, y + 3, SSD1306_WHITE);
}

// Rounded eye; openness 0..1 gives the blink
static inline void drawOpenEye(Adafruit_SSD1306& d, int cx, int cy, int w, int h, float openness) {
  int eh = (int)(h * openness);
  if (eh < 3) {
    d.fillRect(cx - w / 2, cy - 1, w, 3, SSD1306_WHITE);
    return;
  }
  int r = 8;
  if (r > eh / 2) r = eh / 2;
  d.fillRoundRect(cx - w / 2, cy - eh / 2, w, eh, r, SSD1306_WHITE);
}

static inline void drawCaret(Adafruit_SSD1306& d, int cx, int cy) {   // ^
  thickLine(d, cx - 12, cy + 6, cx, cy - 6);
  thickLine(d, cx, cy - 6, cx + 12, cy + 6);
}

static inline void drawChevron(Adafruit_SSD1306& d, int cx, int cy, bool pointsRight) {  // > or <
  int tip = pointsRight ? 10 : -10;
  thickLine(d, cx - tip, cy - 10, cx + tip, cy);
  thickLine(d, cx + tip, cy, cx - tip, cy + 10);
}

static inline void drawFocusGlasses(Adafruit_SSD1306& d, int ox, int oy) {
  const int w = 38, h = 38;
  int lx = EYE_LX + ox - w / 2, rx = EYE_RX + ox - w / 2, y = EYE_Y + oy - h / 2;
  for (int i = 0; i < 2; i++) {
    d.drawRect(lx + i, y + i, w - 2 * i, h - 2 * i, SSD1306_WHITE);
    d.drawRect(rx + i, y + i, w - 2 * i, h - 2 * i, SSD1306_WHITE);
  }
  d.fillRect(lx + w, y + 14, rx - (lx + w), 3, SSD1306_WHITE);
  d.drawLine(lx, y + 14, 0, y + 8, SSD1306_WHITE);
  d.drawLine(rx + w - 1, y + 14, 127, y + 8, SSD1306_WHITE);
}

static inline void updateAnim() {
  uint32_t now = millis();
  if (now >= anim.nextLook) {
    anim.targetX = (int)random(-7, 8);
    anim.targetY = (int)random(-3, 4);
    if (random(3) == 0) anim.targetX = anim.targetY = 0;
    anim.nextLook = now + random(1500, 4000);
  }
  anim.gazeX += (anim.targetX - anim.gazeX) * 0.25f;
  anim.gazeY += (anim.targetY - anim.gazeY) * 0.25f;
  if (now >= anim.nextBlink) {
    anim.blinkStart = now;
    anim.nextBlink = now + random(2000, 6000);
  }
}

static inline float blinkOpenness() {
  uint32_t t = millis() - anim.blinkStart;
  if (t >= 180) return 1.0f;
  return fabsf((float)t - 90.0f) / 90.0f;
}

static inline void drawFace(Adafruit_SSD1306& d) {
  uint32_t now = millis();
  updateAnim();
  Mood m = G.mood;
  if (m < MOOD_E_ANGRY || m > MOOD_E_HAPPY) emoLeave();   // the 15 emotions keep their spring state only while they are on screen
  int ox = 0, oy = 0;

  switch (m) {
    case MOOD_IDLE: {
      uint32_t idle = now - G.lastActivity;
      ox = (int)anim.gazeX;
      oy = (int)anim.gazeY;
      bool yawning = !G.timerRunning && idle > YAWN_AFTER_MS;
      float open = yawning ? 0.45f : blinkOpenness();
      if (G.lowBatt) {   // sleepy, drooping eyes while the battery is low
        if (open > 0.5f) open = 0.5f;
        oy += 4;
      }
      drawOpenEye(d, EYE_LX + ox, EYE_Y + oy, EYE_W, EYE_H, open);
      drawOpenEye(d, EYE_RX + ox, EYE_Y + oy, EYE_W, EYE_H, open);
      if (yawning) d.fillCircle(64, 55, 3 + (int)((now / 300) % 4), SSD1306_WHITE);
      break;
    }
    case MOOD_SLEEP: {
      // slow breathing: the closed eyes sink and thicken on every breath (about 8 s per cycle)
      float br = (sinf(now / 1300.0f) + 1.0f) * 0.5f;
      int dy = (int)(br * 3.0f), lid = 2 + (int)(br * 2.0f);
      d.fillRect(EYE_LX - 14, EYE_Y + dy, 11, lid, SSD1306_WHITE);
      d.fillRect(EYE_LX + 3, EYE_Y + dy, 11, lid, SSD1306_WHITE);
      d.fillRect(EYE_RX - 14, EYE_Y + dy, 11, lid, SSD1306_WHITE);
      d.fillRect(EYE_RX + 3, EYE_Y + dy, 11, lid, SSD1306_WHITE);
      int f = (now / 900) % 3;
      d.setTextSize(1);
      d.setCursor(100, 16 - f * 3);
      d.print("z");
      d.setTextSize(2);
      d.setCursor(110, 6 - f * 2);
      d.print("Z");
      break;
    }
    case MOOD_SURPRISED:
      oy = -7;
      for (int cx : {EYE_LX, EYE_RX}) {
        d.fillCircle(cx, EYE_Y + oy + 4, 15, SSD1306_WHITE);
        d.fillCircle(cx, EYE_Y + oy, 6, SSD1306_BLACK);
      }
      d.setTextSize(1);
      d.setCursor(58, 2);
      d.print("!?");
      break;
    case MOOD_DIZZY: {
      bool alt = (now / 400) % 2;
      if (alt) {
        for (int cx : {EYE_LX, EYE_RX}) {   // spiral "@" eyes
          d.drawCircle(cx, EYE_Y, 14, SSD1306_WHITE);
          d.drawCircle(cx + 1, EYE_Y, 9, SSD1306_WHITE);
          d.drawCircle(cx, EYE_Y, 4, SSD1306_WHITE);
        }
      } else {
        drawChevron(d, EYE_LX, EYE_Y, true);
        drawChevron(d, EYE_RX, EYE_Y, false);
      }
      float a = now / 250.0f;
      for (int i = 0; i < 3; i++) {
        float p = a + i * 2.094f;
        drawStar(d, 64 + (int)(36 * cosf(p)), 9 + (int)(6 * sinf(p)));
      }
      int drop = (now / 80) % 14;
      d.fillTriangle(116, 20 + drop, 113, 27 + drop, 119, 27 + drop, SSD1306_WHITE);
      d.fillCircle(116, 28 + drop, 3, SSD1306_WHITE);
      break;
    }
    case MOOD_HAPPY:
      drawCaret(d, EYE_LX, EYE_Y - 2);
      drawCaret(d, EYE_RX, EYE_Y - 2);
      for (int i = 0; i < 4; i++) {
        d.drawLine(12 + i * 5, 50, 15 + i * 5, 45, SSD1306_WHITE);
        d.drawLine(98 + i * 5, 50, 101 + i * 5, 45, SSD1306_WHITE);
      }
      for (int i = 0; i < 3; i++) {
        int y = 44 - (int)((now / 60 + i * 16) % 46);
        drawHeart(d, i == 0 ? 8 : (i == 1 ? 64 : 119), y);
      }
      break;
    case MOOD_ANGRY:
      ox = (int)((now / 60) % 3) - 1;
      drawOpenEye(d, EYE_LX + ox, EYE_Y + 4, EYE_W, 24, 1.0f);
      drawOpenEye(d, EYE_RX + ox, EYE_Y + 4, EYE_W, 24, 1.0f);
      // brows slope down towards the nose and cut the top of each eye
      d.fillTriangle(20, 8, 56, 8, 56, 30, SSD1306_BLACK);
      d.fillTriangle(72, 8, 108, 8, 72, 30, SSD1306_BLACK);
      thickLine(d, 22, 10, 54, 24);
      thickLine(d, 22, 13, 54, 27);
      thickLine(d, 106, 10, 74, 24);
      thickLine(d, 106, 13, 74, 27);
      d.fillRect(58, 50, 12, 2, SSD1306_WHITE);   // grumpy mouth
      break;
    case MOOD_DJ: {
      int bob = ((now / 250) % 2) ? 2 : 0;          // head bob to the beat
      // lenses
      d.fillRoundRect(18, 16 + bob, 38, 22, 7, SSD1306_WHITE);
      d.fillRoundRect(72, 16 + bob, 38, 22, 7, SSD1306_WHITE);
      // glare stripes
      for (int i = 0; i < 2; i++) {
        d.drawLine(26 + i * 6, 36 + bob, 36 + i * 6, 18 + bob, SSD1306_BLACK);
        d.drawLine(27 + i * 6, 36 + bob, 37 + i * 6, 18 + bob, SSD1306_BLACK);
        d.drawLine(80 + i * 6, 36 + bob, 90 + i * 6, 18 + bob, SSD1306_BLACK);
        d.drawLine(81 + i * 6, 36 + bob, 91 + i * 6, 18 + bob, SSD1306_BLACK);
      }
      // bridge and temples
      d.fillRect(56, 20 + bob, 16, 4, SSD1306_WHITE);
      thickLine(d, 18, 20 + bob, 3, 15 + bob);
      thickLine(d, 110, 20 + bob, 125, 15 + bob);
      // cool smirk
      thickLine(d, 48, 49 + bob, 60, 54 + bob);
      thickLine(d, 60, 54 + bob, 80, 54 + bob);
      thickLine(d, 80, 54 + bob, 88, 48 + bob);
      // equaliser bars on both sides
      for (int i = 0; i < 3; i++) {
        int hL = 3 + (int)((now / 90 + i * 5) % 9);
        int hR = 3 + (int)((now / 110 + i * 7) % 9);
        d.fillRect(3 + i * 5, 62 - hL, 3, hL, SSD1306_WHITE);
        d.fillRect(110 + i * 5, 62 - hR, 3, hR, SSD1306_WHITE);
      }
      drawNote(d, 62, 2 + (int)((now / 120) % 4));
      break;
    }
    case MOOD_BROW: {
      // eyes with detached floating brows that take turns lifting
      uint8_t phase = (now / 600) % 4;
      int liftL = (phase == 1) ? 6 : 0;
      int liftR = (phase == 3) ? 6 : 0;
      float open = blinkOpenness();
      drawOpenEye(d, EYE_LX, EYE_Y + 8, EYE_W, 22, open);
      drawOpenEye(d, EYE_RX, EYE_Y + 8, EYE_W, 22, open);
      d.fillRoundRect(EYE_LX - 15, 10 - liftL, 30, 6, 3, SSD1306_WHITE);
      thickLine(d, EYE_RX - 15, 15 - liftR, EYE_RX + 15, 9 - liftR);
      thickLine(d, EYE_RX - 15, 14 - liftR, EYE_RX + 15, 8 - liftR);
      d.fillRect(56, 54, 16, 2, SSD1306_WHITE);
      break;
    }
    case MOOD_LOOK_LEFT:
    case MOOD_LOOK_RIGHT: {
      bool right = (m == MOOD_LOOK_RIGHT);
      drawChevron(d, EYE_LX + (right ? 8 : -8), EYE_Y, right);
      drawChevron(d, EYE_RX + (right ? 8 : -8), EYE_Y, right);
      break;
    }
    case MOOD_WINK:
      drawCaret(d, EYE_LX, EYE_Y);
      thickLine(d, EYE_RX - 12, EYE_Y, EYE_RX + 12, EYE_Y);
      thickLine(d, 56, 52, 64, 56);
      thickLine(d, 64, 56, 72, 52);
      break;
    case MOOD_WHISTLE:
      drawCaret(d, EYE_LX, EYE_Y - 4);
      drawCaret(d, EYE_RX, EYE_Y - 4);
      d.drawCircle(64, 50, 4, SSD1306_WHITE);
      drawNote(d, 108, 40 - (int)((now / 80) % 30));
      drawNote(d, 14, 34 - (int)((now / 100) % 24));
      break;
    case MOOD_TICKLE: {
      int shake = (now / 80) % 2 ? 2 : -2;
      drawChevron(d, EYE_LX + shake, EYE_Y - 4, true);
      drawChevron(d, EYE_RX + shake, EYE_Y - 4, false);
      d.fillTriangle(52, 46, 76, 46, 64, 60, SSD1306_WHITE);
      break;
    }
    case MOOD_E_ANGRY: case MOOD_E_FRUSTRATED: case MOOD_E_UNIMPRESSED: case MOOD_E_SLEEPY: case MOOD_E_SUSPICIOUS:
    case MOOD_E_SQUINT: case MOOD_E_FURIOUS: case MOOD_E_FOCUSED: case MOOD_E_ANNOYED: case MOOD_E_SKEPTIC:
    case MOOD_E_SAD: case MOOD_E_WORRIED: case MOOD_E_SCARED: case MOOD_E_GLEE: case MOOD_E_HAPPY:
      emoDraw(d, (uint8_t)(m - MOOD_E_ANGRY), now);
      break;
    case MOOD_COUNT:
      break;
  }

  bool glassesMood = (m == MOOD_IDLE || m == MOOD_LOOK_LEFT || m == MOOD_LOOK_RIGHT);
  if (G.timerRunning && glassesMood) drawFocusGlasses(d, ox, oy);
}

static inline void drawLockIcon(Adafruit_SSD1306& d, int x, int y) {
  d.fillRect(x - 1, y - 1, 11, 12, SSD1306_BLACK);
  d.drawRoundRect(x + 2, y, 5, 7, 2, SSD1306_WHITE);
  d.fillRect(x, y + 4, 9, 6, SSD1306_WHITE);
}

static inline void drawTimerPill(Adafruit_SSD1306& d) {
  uint32_t s = (G.timerLeftMs + 999) / 1000;
  char buf[10];
  snprintf(buf, sizeof(buf), "%02u:%02u", (unsigned)(s / 60), (unsigned)(s % 60));
  d.fillRoundRect(0, 0, 45, 11, 3, SSD1306_WHITE);
  // hourglass
  d.fillTriangle(3, 2, 9, 2, 6, 5, SSD1306_BLACK);
  d.fillTriangle(3, 8, 9, 8, 6, 5, SSD1306_BLACK);
  d.setTextSize(1);
  d.setTextColor(SSD1306_BLACK);
  d.setCursor(12, 2);
  d.print(buf);
  d.setTextColor(SSD1306_WHITE);
}

static inline void drawPopup(Adafruit_SSD1306& d) {
  if (millis() >= G.popupUntil) return;
  int len = strlen(G.popup);
  const int maxChars = 20;
  int lines = len > maxChars ? (len > 2 * maxChars ? 3 : 2) : 1;
  int top = SCREEN_H - lines * 9 - 3;
  d.fillRect(0, top, SCREEN_W, SCREEN_H - top, SSD1306_BLACK);
  d.drawRect(0, top, SCREEN_W, SCREEN_H - top, SSD1306_WHITE);
  d.setTextSize(1);
  for (int i = 0; i < lines; i++) {
    char row[maxChars + 1];
    strncpy(row, G.popup + i * maxChars, maxChars);
    row[maxChars] = '\0';
    d.setCursor((SCREEN_W - (int)strlen(row) * 6) / 2, top + 2 + i * 9);
    d.print(row);
  }
}

// Banner from the phone (WhatsApp / Telegram / call / other): icon + sender, about 5 s
static void drawNotifIcon(Adafruit_SSD1306& d, char icon, int x, int y) {
  switch (icon) {
    case 'W':   // chat bubble
      d.drawRoundRect(x, y, 16, 11, 3, SSD1306_WHITE);
      d.fillTriangle(x + 3, y + 10, x + 3, y + 15, x + 8, y + 10, SSD1306_WHITE);
      d.fillRect(x + 4, y + 5, 2, 2, SSD1306_WHITE);
      d.fillRect(x + 7, y + 5, 2, 2, SSD1306_WHITE);
      d.fillRect(x + 10, y + 5, 2, 2, SSD1306_WHITE);
      break;
    case 'T':   // paper plane
      d.drawTriangle(x, y + 7, x + 15, y, x + 10, y + 15, SSD1306_WHITE);
      d.drawLine(x + 15, y, x + 5, y + 10, SSD1306_WHITE);
      d.fillTriangle(x + 5, y + 10, x + 6, y + 14, x + 8, y + 11, SSD1306_WHITE);
      break;
    case 'C':   // phone handset
      d.fillRoundRect(x, y + 1, 6, 5, 1, SSD1306_WHITE);
      d.fillRoundRect(x + 10, y + 10, 6, 5, 1, SSD1306_WHITE);
      d.drawLine(x + 3, y + 5, x + 12, y + 11, SSD1306_WHITE);
      d.drawLine(x + 4, y + 4, x + 13, y + 10, SSD1306_WHITE);
      d.drawLine(x + 9, y + 1, x + 14, y + 6, SSD1306_WHITE);
      break;
    default:    // bell
      d.fillRoundRect(x + 4, y + 1, 8, 9, 3, SSD1306_WHITE);
      d.fillRect(x + 1, y + 10, 14, 2, SSD1306_WHITE);
      d.fillCircle(x + 8, y + 14, 1, SSD1306_WHITE);
      break;
  }
}

static void drawNotif(Adafruit_SSD1306& d) {
  if ((int32_t)(G.notifUntil - millis()) <= 0) return;
  d.fillRect(0, 0, SCREEN_W, 21, SSD1306_BLACK);
  d.drawRect(0, 0, SCREEN_W, 21, SSD1306_WHITE);
  drawNotifIcon(d, G.notifIcon, 3, 3);
  const char* label = G.notifIcon == 'W' ? "WhatsApp" : G.notifIcon == 'T' ? "Telegram" : G.notifIcon == 'C' ? "Call" : "Message";
  d.setTextSize(1);
  d.setCursor(24, 3);
  d.print(label);
  char t[19];
  strncpy(t, G.notifTitle, sizeof(t) - 1);
  t[sizeof(t) - 1] = '\0';
  d.setCursor(24, 12);
  d.print(t);
}

// Study session finished: happy eyes, falling confetti and stars
static inline void drawCelebrate(Adafruit_SSD1306& d) {
  uint32_t now = millis();
  int bob = (now / 150) % 2 ? -2 : 0;
  drawCaret(d, EYE_LX, EYE_Y - 2 + bob);
  drawCaret(d, EYE_RX, EYE_Y - 2 + bob);
  for (int i = 0; i < 18; i++) {
    int x = (i * 47 + 9) % 124 + 2;
    int y = (int)((now / 22 + i * 19) % 76) - 8;
    if (i % 4 == 0) drawStar(d, x, y);
    else d.fillRect(x, y, 2, 2, SSD1306_WHITE);
  }
  for (int i = 0; i < 4; i++) {
    int y = 46 - (int)((now / 50 + i * 14) % 44);
    drawHeart(d, 20 + i * 29, y);
  }
}

// Blinking battery with an exclamation mark, shown while the battery is low
static inline void drawLowBatt(Adafruit_SSD1306& d) {
  d.drawRect(54, 1, 16, 9, SSD1306_WHITE);
  d.fillRect(70, 3, 2, 5, SSD1306_WHITE);
  d.fillRect(56, 3, 3, 5, SSD1306_WHITE);
  if ((millis() / 500) % 2) {
    d.setTextSize(1);
    d.setCursor(76, 2);
    d.print("!");
  }
}

static inline void drawHome(Adafruit_SSD1306& d) {
  if ((int32_t)(G.celebrateUntil - millis()) > 0) drawCelebrate(d);
  else drawFace(d);
  if (G.lowBatt) drawLowBatt(d);
  if (G.timerRunning) drawTimerPill(d);
  if (G.keyLock) drawLockIcon(d, 118, 1);
  if (!G.timerRunning && G.clockSet && G.mood != MOOD_SLEEP) {
    char clk[8];
    formatClock(clk, sizeof(clk), false);
    d.setTextSize(1);
    d.setCursor(1, 2);
    d.print(clk);
  }
  if (G.mute) {
    d.setTextSize(1);
    d.setCursor(108, 2);
    d.print("M");
  }
  if (G.wifiOn) {
    d.setTextSize(1);
    d.setCursor(96, 2);
    d.print("W");
  }
  drawPopup(d);
  drawNotif(d);
}
