#include <Arduino.h>
#include <Wire.h>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>
#include <LittleFS.h>
#include <esp_sleep.h>
#include <esp_task_wdt.h>
#include "config.h"
#include "faces.h"
#include "menu.h"
#include "network_ota.h"
#include "boot_anim.h"
#include "proto.h"

static Adafruit_SSD1306 display(SCREEN_W, SCREEN_H, &Wire, -1);
static bool displayOk = false;

// ---------- Debounced input with multi-click and long press ----------
struct InputEvent {
  bool pressed = false;   // debounced press edge
  bool longStart = false;
  bool xlongStart = false;
  bool released = false;
  uint8_t clicks = 0;     // reported once the multi-click window closes
};

class Input {
 public:
  Input(uint8_t pin, bool activeLow, uint32_t longMs, uint32_t xlongMs = 0)
      : pin_(pin), activeLow_(activeLow), longMs_(longMs), xlongMs_(xlongMs) {}

  void begin() {
    pinMode(pin_, activeLow_ ? INPUT_PULLUP : INPUT_PULLDOWN);
    // Ignore anything already held at boot (e.g. the wake-up press)
    raw_ = stable_ = read();
    longFired_ = xlongFired_ = stable_;
    changedAt_ = downAt_ = millis();
    count_ = 0;
  }

  bool isDown() const { return stable_; }

  // Swallow the current press so it produces no click or long press
  void cancel() {
    longFired_ = xlongFired_ = true;
    count_ = 0;
  }

  InputEvent poll() {
    InputEvent e;
    uint32_t now = millis();
    bool r = read();
    if (r != raw_) {
      raw_ = r;
      changedAt_ = now;
    }
    if (r != stable_ && now - changedAt_ >= DEBOUNCE_MS) {
      stable_ = r;
      if (stable_) {
        downAt_ = now;
        longFired_ = xlongFired_ = false;
        e.pressed = true;
      } else {
        e.released = true;
        if (!longFired_) {
          count_++;
          releasedAt_ = now;
        }
      }
    }
    if (stable_ && !longFired_ && now - downAt_ >= longMs_) {
      longFired_ = true;
      count_ = 0;
      e.longStart = true;
    }
    if (stable_ && xlongMs_ && !xlongFired_ && now - downAt_ >= xlongMs_) {
      xlongFired_ = true;
      e.xlongStart = true;
    }
    if (!stable_ && count_ && now - releasedAt_ >= MULTICLICK_MS) {
      e.clicks = count_;
      count_ = 0;
    }
    return e;
  }

 private:
  bool read() const { return digitalRead(pin_) == (activeLow_ ? LOW : HIGH); }
  uint8_t pin_;
  bool activeLow_;
  uint32_t longMs_, xlongMs_;
  bool raw_ = false, stable_ = false, longFired_ = false, xlongFired_ = false;
  uint32_t changedAt_ = 0, downAt_ = 0, releasedAt_ = 0;
  uint8_t count_ = 0;
};

static Input touchLeft(PIN_TOUCH_LEFT, false, TOUCH_LONG_MS);
static Input touchRight(PIN_TOUCH_RIGHT, false, TOUCH_LONG_MS, TOUCH_HOLD_MS);   // xlong = hold 2 s (touch mapper)
static Input touchTop(PIN_TOUCH_TOP, false, TOUCH_LONG_MS, TOUCH_HOLD_MS);
static Input btn1(PIN_BTN_1, true, BTN1_LONG_MS);
static Input btn2(PIN_BTN_2, true, BTN2_LONG_MS);
static bool touchReady = false;

// ---------- Battery ----------
// GPIO 2 -> 100k/100k divider. Each sample is 8 ADC reads averaged, the last BAT_RING samples
// (16 x 500 ms = 8 s) are averaged again (moving average). 3.20 V = 0 %, 4.20 V = 100 %.
static float batRing[BAT_RING];
static uint8_t batIdx = 0;
static bool batFilled = false;

static void readBattery(bool first) {
#if BATTERY_MONITOR
  (void)first;
  uint32_t sum = 0;
  for (int i = 0; i < 8; i++) sum += analogReadMilliVolts(PIN_BAT_ADC);
  float v = (sum / 8) * BAT_DIVIDER_RATIO / 1000.0f;
  if (!batFilled) {   // seed the window so the first reading is already usable
    for (int i = 0; i < BAT_RING; i++) batRing[i] = v;
    batFilled = true;
  } else {
    batRing[batIdx] = v;
    batIdx = (batIdx + 1) % BAT_RING;
  }
  float avg = 0;
  for (int i = 0; i < BAT_RING; i++) avg += batRing[i];
  avg /= BAT_RING;
  if (avg < BAT_PRESENT_V) {   // nothing wired to GPIO 2: unknown, never block updates or show low battery
    G.voltage = 0.0f;
    G.batteryPct = -1;
    G.lowBatt = false;
    G.battCutoff = false;
    return;
  }
  G.voltage = avg;
  static uint8_t cutCount = 0;   // consecutive samples under the cutoff
  cutCount = (avg < BAT_CUTOFF_V) ? (cutCount < 255 ? cutCount + 1 : 255) : 0;
  G.battCutoff = cutCount >= BAT_CUTOFF_SAMPLES || (first && avg < BAT_CUTOFF_V);
  float p = (avg - BAT_EMPTY_V) / (BAT_FULL_V - BAT_EMPTY_V) * 100.0f;
  G.batteryPct = p < 0 ? 0 : (p > 100 ? 100 : (int)(p + 0.5f));
  if (G.batteryPct < BAT_LOW_PCT) G.lowBatt = true;
  else if (G.batteryPct >= BAT_LOW_PCT + 3) G.lowBatt = false;   // hysteresis, no flicker around 15 %
#else
  (void)first;
  G.voltage = 0.0f;
  G.batteryPct = -1;
  G.lowBatt = false;
#endif
}

// ---------- Power ----------
// lowBatt = true: the cell fell under BAT_CUTOFF_V, stop everything to protect it
static void enterDeepSleep(bool lowBatt = false) {
  wifiStop();
  if (displayOk) {
    display.clearDisplay();
    display.setTextWrap(false);
    display.setTextColor(SSD1306_WHITE);
    if (lowBatt) {
      centerText(display, "BATTERY EMPTY", 14, 1);
      centerText(display, "CHARGE ME", 30, 2);
    } else {
      centerText(display, "BYE!", 24, 2);
    }
    display.display();
  }
  if (lowBatt) {
    for (int i = 0; i < 30; i++) {   // leave the message readable for 1.5 s
      esp_task_wdt_reset();
      delay(50);
    }
  }
  // Wait for release, otherwise the chip wakes immediately
  while (digitalRead(PIN_BTN_1) == LOW || digitalRead(PIN_BTN_2) == LOW) {
    esp_task_wdt_reset();
    delay(10);
  }
  delay(100);
  if (displayOk) {
    display.clearDisplay();
    display.display();
    display.ssd1306_command(SSD1306_DISPLAYOFF);
  }
  esp_deep_sleep_enable_gpio_wakeup((1ULL << PIN_BTN_1) | (1ULL << PIN_BTN_2), ESP_GPIO_WAKEUP_GPIO_LOW);
  esp_deep_sleep_start();
}

// ---------- Stored animation (/anim.bin, 1024-byte frames) ----------
static File animFile;
static bool animOn = false;
static uint16_t animFrames = 0;
static uint32_t animT0 = 0;
static int animLast = -1;

static void animStop() {
  if (animOn) animFile.close();
  animOn = false;
  G.animActive = false;
}

static void animService() {
  if (G.animReq == 0 && !(animOn && (G.streaming || G.alarmRinging))) return;
  uint8_t req = G.animReq;
  G.animReq = 0;
  if (animOn && (G.streaming || G.alarmRinging)) req = 2;
  if (req == 2) {
    animStop();
  } else if (req == 1) {
    animStop();
    if (G.streaming) return;
    animFile = LittleFS.open("/anim.bin", "r");
    if (!animFile) {
      showPopup("NO ANIMATION SAVED", 2000);
      return;
    }
    animFrames = animFile.size() / 1024;
    if (animFrames == 0) {
      animFile.close();
      return;
    }
    animOn = true;
    G.animActive = true;
    animT0 = millis();
    animLast = -1;
    wakeUp();
  }
}

// ---------- Input handling ----------
// Routine from the app: night sleep (screen off) and morning wake-up, needs the synced clock
static void schedService() {
  static uint32_t lastKey = 0;
  LocalTime t;
  if (!localTime(t)) return;
  int m = t.h * 60 + t.m;
  uint32_t key = t.dayNo * 1440UL + m;
  if (key == lastKey) return;
  lastKey = key;
  if (G.schedSleepMin >= 0 && m == G.schedSleepMin) {
    G.mood = MOOD_SLEEP;
    screenSet(false);
  }
  if (G.schedWakeMin >= 0 && m == G.schedWakeMin) {
    screenSet(true);
    wakeUp();
    setMood(MOOD_HAPPY, 6000);
    showPopup("GOOD MORNING!", 5000);
    fxNotify(300);
  }
}

static void handleButtons() {
  InputEvent a = btn1.poll();
  InputEvent b = btn2.poll();

  if (a.pressed || b.pressed) {
    if (G.screenOff) {   // first press only wakes the screen
      screenSet(true);
      btn1.cancel();
      btn2.cancel();
      return;
    }
    wakeUp();
    if (animOn) {   // any key ends the stored animation
      animStop();
      btn1.cancel();
      btn2.cancel();
      return;
    }
    if (G.alarmRinging) {
      alarmDismiss();
      btn1.cancel();
      btn2.cancel();
      return;
    }
  }

  if (a.longStart && !G.bleOta) enterDeepSleep();
  if (G.bleOta) return;   // no menu or reset keys while a firmware transfer runs

  // Two-button navigation.
  //   Home pages: BTN1 = next page, BTN1 x2 = open menu, BTN1 x3 = mute, BTN2 = select (depends on the page)
  //   Menu:  BTN1 = back, BTN2 = next, BTN2 x2 = open/select
  //   Stream: BTN1 = stop the live stream
  if (G.streaming) {
    if (a.clicks == 1) G.streamStopReq = true;
  } else if (screen != SCR_HOME) {
    if (a.clicks == 1) menuKey(KEY_BACK);
    if (b.clicks == 1) menuKey(KEY_NEXT);
    else if (b.clicks >= 2) menuKey(KEY_OPEN);
  } else {
    if (a.clicks == 1) {
      if (M.on) {   // NEXT leaves music mode (the app is told, so it does not bring it straight back)
        musicStop();
        sendResp("EVT:MUS_EXIT");
      }
      pageNext();
      wakeUp();
    } else if (a.clicks == 2) menuToggle();
    else if (a.clicks >= 3) {
      G.mute = !G.mute;
      wakeUp();
      showPopup(G.mute ? "SILENT MODE ON" : "SOUND ON");
    }
    if (b.clicks) {
      if (M.on) sendResp("EVT:MUS_TOGGLE");   // SELECT = play/pause on the phone
      else pageSelect(b.clicks);
    }
  }

  if (b.longStart && !G.bleOta) ESP.restart();
}

static void handleTouch() {
  if (!touchReady) {
    if (millis() < TOUCH_IGNORE_BOOT_MS) return;
    touchLeft.begin();
    touchRight.begin();
    touchTop.begin();
    touchReady = true;
  }
  InputEvent l = touchLeft.poll();
  InputEvent r = touchRight.poll();
  InputEvent t = touchTop.poll();
  if (G.keyLock || G.bleOta) return;

  if (l.pressed || r.pressed || t.pressed) {
    if (G.screenOff) {   // first touch only wakes the screen
      screenSet(true);
      touchLeft.cancel();
      touchRight.cancel();
      touchTop.cancel();
      return;
    }
    if (G.mood == MOOD_SLEEP && screen == SCR_HOME && !G.streaming) {   // asleep (dimmed face): the first touch only wakes it
      wakeUp();
      fxNotify(30);
      touchLeft.cancel();
      touchRight.cancel();
      touchTop.cancel();
      return;
    }
    wakeUp();
    fxNotify(30);
    if (animOn) {
      animStop();
      touchLeft.cancel();
      touchRight.cancel();
      touchTop.cancel();
      return;
    }
    if (G.alarmRinging) {
      alarmDismiss();
      touchLeft.cancel();
      touchRight.cancel();
      touchTop.cancel();
      return;
    }
  }

  if (G.streaming) {   // the phone owns the screen, left touch = back = stop
    if (l.clicks) menuKey(KEY_BACK);
    return;
  }
  if (screen != SCR_HOME) {   // soft keys
    if (l.clicks) menuKey(KEY_BACK);
    if (r.clicks) menuKey(KEY_OPEN);
    if (t.clicks) menuKey(KEY_NEXT);
    if (t.longStart) menuKey(KEY_NEXT_LONG);
    return;
  }

  // Left + Right together
  if ((l.pressed && touchRight.isDown()) || (r.pressed && touchLeft.isDown())) {
    if (tmapRun(TMAP[TM_COMBO])) fxNotify(150);
    touchLeft.cancel();
    touchRight.cancel();
    touchTop.cancel();
    return;
  }

  // Page specific roles that stay fixed: notes (Left / Right single tap scroll), Pomodoro (Top single tap start / pause)
  bool topSingleFixed = false, leftSingleFixed = false, rightSingleFixed = false;
  if (G.homePage == 3) {
    leftSingleFixed = rightSingleFixed = true;
    if (l.clicks == 1) notesScroll(false);
    if (r.clicks == 1) notesScroll(true);
  } else if (G.homePage == 2) {
    topSingleFixed = true;
    if (t.clicks == 1) pageSelect(1);
  }

  // Everything else follows the touch mapper (NVS "echo_tmap"). Three or more quick taps count as a double tap.
  auto fire = [](const InputEvent& e, uint8_t sSingle, uint8_t sDouble, uint8_t sHold, bool singleFixed) {
    bool did = false;
    if (e.xlongStart) did |= tmapRun(TMAP[sHold]);
    if (e.clicks == 1 && !singleFixed) did |= tmapRun(TMAP[sSingle]);
    else if (e.clicks >= 2) did |= tmapRun(TMAP[sDouble]);
    if (did && e.xlongStart) fxNotify(250);
  };
  fire(t, TM_TOP_SINGLE, TM_TOP_DOUBLE, TM_TOP_HOLD, topSingleFixed);
  fire(l, TM_LEFT_SINGLE, TM_LEFT_DOUBLE, TM_LEFT_HOLD, leftSingleFixed);
  fire(r, TM_RIGHT_SINGLE, TM_RIGHT_DOUBLE, TM_RIGHT_HOLD, rightSingleFixed);

  // Keep the pose while the finger stays on the sensor
  if (touchTop.isDown() && G.mood == MOOD_HAPPY) G.moodUntil = millis() + 1500;
  if (touchLeft.isDown() && G.mood == MOOD_ANGRY) G.moodUntil = millis() + 1000;
  if (touchRight.isDown() && (G.mood == MOOD_TICKLE || G.mood == MOOD_ANGRY)) G.moodUntil = millis() + 1000;
}

static void updateMood() {
  uint32_t now = millis();
  if (G.mood != MOOD_IDLE && G.mood != MOOD_SLEEP && (int32_t)(now - G.moodUntil) >= 0) {
    G.mood = MOOD_IDLE;
  }
  if (G.mood == MOOD_IDLE && screen == SCR_HOME && !G.timerRunning && !G.streaming && !G.alarmRinging &&
      now - G.lastActivity >= SLEEP_AFTER_MS && !(M.on && M.playing)) {
    G.mood = MOOD_SLEEP;
  }
  // gentle reminder every minute while the battery is low
  static uint32_t lastLowWarn = 0;
  if (G.lowBatt && screen == SCR_HOME && G.mood != MOOD_SLEEP && now - lastLowWarn >= 60000UL) {
    lastLowWarn = now;
    char b[24];
    snprintf(b, sizeof(b), "BATTERY LOW %d%%", G.batteryPct);
    showPopup(b, 3000);
    fxNotify(200);
  }
}

static void render() {
  static uint32_t lastFrame = 0;
  if (!displayOk || G.screenOff || millis() - lastFrame < 50) return;
  lastFrame = millis();
  if (G.bleOta) {   // firmware transfer progress
    int pct = otaTotal ? (int)((uint64_t)otaWritten * 100 / otaTotal) : 0;
    display.clearDisplay();
    display.setTextColor(SSD1306_WHITE);
    centerText(display, "UPDATING...", 8, 1);
    display.drawRect(4, 24, 120, 14, SSD1306_WHITE);
    display.fillRect(6, 26, 116 * pct / 100, 10, SSD1306_WHITE);
    char pb[8];
    snprintf(pb, sizeof(pb), "%d%%", pct);
    centerText(display, pb, 44, 2);
    display.display();
    return;
  }
  // sleeping: dim the OLED, restore the contrast on wake
  static bool dimNow = false;
  bool wantDim = (G.mood == MOOD_SLEEP && screen == SCR_HOME && !G.streaming);
  if (wantDim != dimNow) {
    dimNow = wantDim;
    G.dimmed = wantDim;
    if (wantDim) {
      display.ssd1306_command(SSD1306_SETCONTRAST);
      display.ssd1306_command(OLED_CONTRAST_DIM);
    } else {
      display.dim(false);
      if (G.userContrast != 0xCF) {           // back to the brightness the app asked for
        display.ssd1306_command(SSD1306_SETCONTRAST);
        display.ssd1306_command(G.userContrast);
      }
    }
  }
  if (animOn && !G.alarmRinging) {   // stored animation from /anim.bin
    int idx = (int)(((millis() - animT0) * G.animFps / 1000UL) % animFrames);
    if (idx != animLast) {
      animLast = idx;
      animFile.seek((uint32_t)idx * 1024);
      if (animFile.read(display.getBuffer(), 1024) == 1024) display.display();
    }
    return;
  }
  if (G.streaming && streamHasFrame && !G.alarmRinging) {   // live frames from the phone
    if (streamTakeFrame(display.getBuffer())) display.display();
    return;
  }
  display.clearDisplay();
  display.setTextColor(SSD1306_WHITE);
  if (G.alarmRinging) drawAlarmAlert(display);
  else drawScreen(display);
  display.display();
}

void setup() {
  setCpuFrequencyMhz(80);
  Serial.begin(115200);

  esp_task_wdt_init(WDT_TIMEOUT_S, true);
  esp_task_wdt_add(NULL);

  btn1.begin();
  btn2.begin();
  fxBegin();
  analogSetPinAttenuation(PIN_BAT_ADC, ADC_11db);
  readBattery(true);

  if (!LittleFS.begin(true)) Serial.println("LittleFS mount failed");
  schedLoad();
  tmapLoad();
  telemInit();

  Wire.begin(PIN_SDA, PIN_SCL);
  Wire.setClock(400000);
  displayOk = display.begin(SSD1306_SWITCHCAPVCC, OLED_ADDR);
  if (displayOk) {
    display.setTextWrap(false);
    display.clearDisplay();
    display.setTextColor(SSD1306_WHITE);
    bool logo = false;   // custom boot logo: /boot.bin, one 1024-byte frame (uploaded from the app) wins over the animation
    File lf = LittleFS.open("/boot.bin", "r");
    if (lf && lf.size() == 1024) logo = (lf.read(display.getBuffer(), 1024) == 1024);
    if (lf) lf.close();
    if (logo) {
      display.display();
      for (int i = 0; i < 24; i++) {   // about 1.2 s
        esp_task_wdt_reset();
        delay(50);
      }
    } else if (!G.battCutoff) {
      playEchoBootAnimation(display);   // orb, laser sweep, ECHO logo, collapse; leaves a black screen for the idle eyes
    }
  } else {
    Serial.println("SSD1306 init failed");
  }

  if (G.battCutoff) enterDeepSleep(true);   // cell already below the cutoff at power-up

  networkBegin(&display);
  randomSeed(esp_random());
  G.lastActivity = millis();
  esp_task_wdt_reset();
}

void loop() {
  esp_task_wdt_reset();

  static uint32_t lastBattery = 0;
  if (millis() - lastBattery >= 500) {
    lastBattery = millis();
    readBattery(false);
  }

  if (G.battCutoff && !G.bleOta) enterDeepSleep(true);

  if (G.bootReplay) {                                   // BOOT command: play the boot animation once, then the eyes carry on
    G.bootReplay = false;
    if (!G.streaming && !G.screenOff && !G.bleOta) playEchoBootAnimation(display);
  }

  telemPoll(millis());
  handleButtons();
  handleTouch();
  serviceClocks();
  animService();
  schedService();
  if ((G.alarmRinging || (int32_t)(G.celebrateUntil - millis()) > 0) && G.screenOff) screenSet(true);   // alarm and timer-done must be visible
  updateMood();
  networkLoop();
  fxUpdate();
  render();
  delay(5);
}
