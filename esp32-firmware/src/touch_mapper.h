#pragma once
// ECHO OS 1.5.0: customizable touch actions. Ten slots (Top, Left, Right x single / double / hold, plus Left+Right together)
// each run one action. The choices live in Preferences (NVS) namespace "echo_tmap" and survive reboots and power-off.
// Gesture detection itself is the existing non-blocking millis() code in main.cpp (Input class); this file is the table,
// the storage and the action runner. Included from menu.h after pages.h.
#include <Arduino.h>
#include <Preferences.h>
#include "config.h"

static void sendResp(const char* s);   // defined in proto.h

#define TMAP_NS "echo_tmap"
#define TMAP_SLOTS 10

enum TmapSlot : uint8_t {
  TM_TOP_SINGLE, TM_TOP_DOUBLE, TM_TOP_HOLD,
  TM_LEFT_SINGLE, TM_LEFT_DOUBLE, TM_LEFT_HOLD,
  TM_RIGHT_SINGLE, TM_RIGHT_DOUBLE, TM_RIGHT_HOLD,
  TM_COMBO
};

static const char* const TMAP_SLOT_NAMES[TMAP_SLOTS] = {
  "TOP_SINGLE", "TOP_DOUBLE", "TOP_HOLD", "LEFT_SINGLE", "LEFT_DOUBLE", "LEFT_HOLD",
  "RIGHT_SINGLE", "RIGHT_DOUBLE", "RIGHT_HOLD", "COMBO"
};

// The first 14 are the requested list; the last 5 keep the 1.4.0 reactions available (look left/right, surprised, whistle, purr).
enum TmapAction : uint8_t {
  TA_NONE, TA_NEXT_PAGE, TA_PREV_PAGE, TA_MOOD_HAPPY, TA_MOOD_WINK, TA_MOOD_ANGRY, TA_MOOD_DIZZY, TA_MOOD_TICKLE,
  TA_MOOD_RANDOM, TA_TIMER_TOGGLE, TA_SLEEP_TOGGLE, TA_MUSIC_TOGGLE, TA_MUTE_TOGGLE, TA_SHOW_CLOCK,
  TA_MOOD_SURPRISED, TA_MOOD_LOOK_LEFT, TA_MOOD_LOOK_RIGHT, TA_MOOD_WHISTLE, TA_MOOD_PURR,
  TA_COUNT
};

static const char* const TMAP_ACTION_NAMES[TA_COUNT] = {
  "NONE", "NEXT_PAGE", "PREV_PAGE", "MOOD_HAPPY", "MOOD_WINK", "MOOD_ANGRY", "MOOD_DIZZY", "MOOD_TICKLE",
  "MOOD_RANDOM", "TIMER_TOGGLE", "SLEEP_TOGGLE", "MUSIC_TOGGLE", "MUTE_TOGGLE", "SHOW_CLOCK",
  "MOOD_SURPRISED", "MOOD_LOOK_LEFT", "MOOD_LOOK_RIGHT", "MOOD_WHISTLE", "MOOD_PURR"
};

// Defaults are what the touch sensors did before 1.5.0, so nothing feels different until you change it.
static const uint8_t TMAP_DEFAULTS[TMAP_SLOTS] = {
  TA_MOOD_SURPRISED, TA_MOOD_WINK, TA_MOOD_PURR,
  TA_MOOD_LOOK_LEFT, TA_MOOD_WINK, TA_MOOD_ANGRY,
  TA_MOOD_LOOK_RIGHT, TA_MOOD_WHISTLE, TA_MOOD_TICKLE,
  TA_MOOD_TICKLE
};

static uint8_t TMAP[TMAP_SLOTS] = {
  TA_MOOD_SURPRISED, TA_MOOD_WINK, TA_MOOD_PURR, TA_MOOD_LOOK_LEFT, TA_MOOD_WINK,
  TA_MOOD_ANGRY, TA_MOOD_LOOK_RIGHT, TA_MOOD_WHISTLE, TA_MOOD_TICKLE, TA_MOOD_TICKLE
};

static inline int tmapFindSlot(const char* s) {
  for (int i = 0; i < TMAP_SLOTS; i++)
    if (strcasecmp(s, TMAP_SLOT_NAMES[i]) == 0) return i;
  return -1;
}

static inline int tmapFindAction(const char* s) {
  for (int i = 0; i < TA_COUNT; i++)
    if (strcasecmp(s, TMAP_ACTION_NAMES[i]) == 0) return i;
  return -1;
}

static inline void tmapLoad() {
  memcpy(TMAP, TMAP_DEFAULTS, sizeof(TMAP));
  Preferences p;
  if (!p.begin(TMAP_NS, true)) return;   // nothing saved yet
  for (int i = 0; i < TMAP_SLOTS; i++) {
    uint8_t v = p.getUChar(TMAP_SLOT_NAMES[i], TMAP_DEFAULTS[i]);
    TMAP[i] = v < TA_COUNT ? v : TMAP_DEFAULTS[i];
  }
  p.end();
}

// Saves one slot at once. False if the flash write failed.
static inline bool tmapSet(int slot, int action) {
  if (slot < 0 || slot >= TMAP_SLOTS || action < 0 || action >= TA_COUNT) return false;
  Preferences p;
  if (!p.begin(TMAP_NS, false)) return false;
  size_t n = p.putUChar(TMAP_SLOT_NAMES[slot], (uint8_t)action);
  p.end();
  if (n == 0) return false;
  TMAP[slot] = (uint8_t)action;
  return true;
}

static inline bool tmapReset() {
  Preferences p;
  if (!p.begin(TMAP_NS, false)) return false;
  p.clear();
  p.end();
  memcpy(TMAP, TMAP_DEFAULTS, sizeof(TMAP));
  return true;
}

// "TMAP:{"v":1,"s":[...]}" with the action of each slot in slot order. Returns the length, 0 on overflow.
static inline int tmapJson(char* b, size_t cap) {
  size_t pos = (size_t)snprintf(b, cap, "TMAP:{\"v\":1,\"s\":[");
  for (int i = 0; i < TMAP_SLOTS; i++) {
    int w = snprintf(b + pos, cap - pos, "%s\"%s\"", i ? "," : "", TMAP_ACTION_NAMES[TMAP[i]]);
    if (w < 0 || pos + (size_t)w + 3 >= cap) return 0;
    pos += (size_t)w;
  }
  b[pos++] = ']';
  b[pos++] = '}';
  b[pos] = 0;
  return (int)pos;
}

// Runs one action. Returns true if it did something (the caller then gives the short vibration/beep).
static inline bool tmapRun(uint8_t action) {
  switch (action) {
    case TA_NONE:
      return false;
    case TA_NEXT_PAGE:
    case TA_PREV_PAGE:
    case TA_SHOW_CLOCK:
      if (M.on) {   // leaving music mode, same as NEXT on the pet
        musicStop();
        sendResp("EVT:MUS_EXIT");
      }
      if (action == TA_NEXT_PAGE) pageNext();
      else if (action == TA_PREV_PAGE) pageSet((uint8_t)(G.homePage + PAGE_COUNT - 1));
      else pageSet(1);
      return true;
    case TA_MOOD_HAPPY: setMood(MOOD_HAPPY, 3000); return true;
    case TA_MOOD_WINK: setMood(MOOD_WINK, 2000); return true;
    case TA_MOOD_ANGRY:
      setMood(MOOD_ANGRY, 2500);
      showPopup("HAATH HATAO!", 2500);
      return true;
    case TA_MOOD_DIZZY:
      setMood(MOOD_DIZZY, 3200);
      showPopup("OUCH! MAT MARO!", 3000);
      return true;
    case TA_MOOD_TICKLE:
      setMood(MOOD_TICKLE, 2000);
      showPopup("HEHE! GUDGUDI!", 2000);
      return true;
    case TA_MOOD_RANDOM: {
      static const Mood pool[] = {MOOD_HAPPY, MOOD_WINK, MOOD_SURPRISED, MOOD_WHISTLE, MOOD_LOOK_LEFT, MOOD_LOOK_RIGHT, MOOD_TICKLE, MOOD_DIZZY};
      setMood(pool[random(0, 8)], 2000);
      return true;
    }
    case TA_TIMER_TOGGLE:
      if (G.timerRunning) {
        timerPause();
        showPopup("TIMER PAUSED");
      } else {
        if (G.timerLeftMs == G.timerPresetMs && G.timerPresetMs != POMODORO_MIN * 60000UL) timerStart(POMODORO_MIN);
        else timerStart();
        showPopup("TIMER RUNNING");
      }
      return true;
    case TA_SLEEP_TOGGLE:
      if (G.mood == MOOD_SLEEP) {
        wakeUp();
      } else {
        G.mood = MOOD_SLEEP;   // dimmed sleeping face; any touch or key wakes it
        G.moodUntil = 0;
      }
      return true;
    case TA_MUSIC_TOGGLE:
      sendResp("EVT:MUS_TOGGLE");   // the app plays or pauses the phone's player
      return true;
    case TA_MUTE_TOGGLE:
      G.mute = !G.mute;
      showPopup(G.mute ? "SILENT MODE ON" : "SOUND ON");
      return true;
    case TA_MOOD_SURPRISED: setMood(MOOD_SURPRISED, 1500); return true;
    case TA_MOOD_LOOK_LEFT: setMood(MOOD_LOOK_LEFT, 1500); return true;
    case TA_MOOD_LOOK_RIGHT: setMood(MOOD_LOOK_RIGHT, 1500); return true;
    case TA_MOOD_WHISTLE: setMood(MOOD_WHISTLE, 2500); return true;
    case TA_MOOD_PURR:
      setMood(MOOD_HAPPY, 4500);
      showPopup("PRRR... :)", 3000);
      return true;
  }
  return false;
}
