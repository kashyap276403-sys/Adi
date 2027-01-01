#pragma once
// ECHO OS app link: BLE service for the Android app (commands, status, live
// stream, storage manager, BLE OTA). Wire format: docs/BLE_API_SPEC.md.
// Included by main.cpp after network_ota.h.
#include <NimBLEDevice.h>
#include <Update.h>
#include <LittleFS.h>
#include <esp_ota_ops.h>
#include <esp_partition.h>
#include <esp_task_wdt.h>
#include <Adafruit_SSD1306.h>
#include "config.h"
#include "menu.h"
#include "telemetry.h"

// ---------- Limits ----------
#define STREAM_HDR       4
#define FRAME_BYTES      1024            // 128*64/8, native SSD1306 page layout
#define CMD_MAX          128
#define CMDQ_N           8
#define OTA_MAX_PKT      244             // ATT payload at MTU 247
#define OTA_RING_SLOTS   24
#define OTA_ACK_EVERY    8
#define OTA_WINDOW       16
#define OTA_HDR_BYTES    128
#define OTA_MIN_SIZE     65536UL
#define OTA_RX_TIMEOUT_MS 10000UL
#define OTA_PROTO_VER    1
#define AUTH_MAX_FAILS   3
#define AUTH_LOCKOUT_MS  30000UL
#define STATUS_PERIOD_MS 5000UL
#define SLOT_CONFIRM_MS  15000UL
#define BATT_ABORT_V     3.40f
#define BATT_ABORT_MS    3000UL

enum OtaErr : uint8_t {
  OE_NONE = 0, OE_BATT = 1, OE_STREAM = 2, OE_BAD_HDR = 3, OE_SIZE = 4, OE_BUSY = 5, OE_AUTH = 6,
  OE_FLASH = 7, OE_CRC = 8, OE_TIMEOUT = 9, OE_WIFI = 10, OE_VERSION = 11, OE_TAG = 12,
  OE_OVERFLOW = 13, OE_INCOMPLETE = 14, OE_BAD_CMD = 15, OE_BATT_DROP = 16
};

// ---------- Small helpers ----------
static portMUX_TYPE protoMux = portMUX_INITIALIZER_UNLOCKED;

static inline bool reached(uint32_t now, uint32_t t) { return (int32_t)(now - t) >= 0; }
static inline uint32_t rd32(const uint8_t* p) { return p[0] | (p[1] << 8) | (p[2] << 16) | ((uint32_t)p[3] << 24); }
static inline uint16_t rd16(const uint8_t* p) { return p[0] | (p[1] << 8); }
static inline bool startsCI(const char* s, const char* p) { return strncasecmp(s, p, strlen(p)) == 0; }
static inline bool eqCI(const char* s, const char* p) { return strcasecmp(s, p) == 0; }

static bool ctEq(const char* a, const char* b) {   // constant-time compare
  size_t la = strlen(a), lb = strlen(b);
  uint8_t d = (la != lb);
  for (size_t i = 0; i < lb; i++) d |= (uint8_t)((i < la ? a[i] : 0) ^ b[i]);
  return d == 0;
}

static uint32_t crc32Update(uint32_t crc, const uint8_t* d, size_t n) {   // zlib compatible
  static const uint32_t tab[16] = {
    0x00000000, 0x1DB71064, 0x3B6E20C8, 0x26D930AC, 0x76DC4190, 0x6B6B51F4, 0x4DB26158, 0x5005713C,
    0xEDB88320, 0xF00F9344, 0xD6D6A3E8, 0xCB61B38C, 0x9B64C2B0, 0x86D3D2D4, 0xA00AE278, 0xBDBDF21C};
  for (size_t i = 0; i < n; i++) {
    crc ^= d[i];
    crc = (crc >> 4) ^ tab[crc & 0x0F];
    crc = (crc >> 4) ^ tab[crc & 0x0F];
  }
  return crc;
}

struct JBuf {   // bounded snprintf appender
  char* b;
  size_t cap;
  size_t n;
  bool over;
  void add(const char* fmt, ...) {
    if (over) return;
    va_list ap;
    va_start(ap, fmt);
    int r = vsnprintf(b + n, cap - n, fmt, ap);
    va_end(ap);
    if (r < 0 || (size_t)r >= cap - n) {
      over = true;
      b[n] = 0;
    } else {
      n += (size_t)r;
    }
  }
  void str(const char* s) {   // JSON string with escaping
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
    unsigned char c = (unsigned char)*src;
    if (c >= 0x20 && c <= 0x7E && c != '"' && c != '\\') dst[o++] = (char)c;
  }
  dst[o] = 0;
}

// ---------- State ----------
static NimBLEServer* bleSrv = nullptr;
static NimBLECharacteristic *chCmd, *chStat, *chStor, *chStrm, *chOctl, *chOdat;
static volatile bool bleConnected = false, authed = false, evtDisc = false;
static volatile uint16_t bleMtu = 23;
static uint16_t bleConnId = 0;
static uint8_t authFails = 0;
static uint32_t authLockUntil = 0;
static bool statusDirty = false;
static uint32_t lastStatusAt = 0;
static bool slotConfirmed = false;
static bool cleanActive = false;

struct CmdSlot { uint8_t len; char s[CMD_MAX + 1]; };
static CmdSlot cmdQ[CMDQ_N];
static volatile uint8_t cmdHead = 0, cmdTail = 0;

static bool cmdPush(const uint8_t* d, size_t n) {
  if (n == 0 || n > CMD_MAX) return false;
  bool ok;
  portENTER_CRITICAL(&protoMux);
  uint8_t nh = (cmdHead + 1) % CMDQ_N;
  ok = (nh != cmdTail);
  if (ok) {
    memcpy(cmdQ[cmdHead].s, d, n);
    cmdQ[cmdHead].s[n] = 0;
    cmdQ[cmdHead].len = (uint8_t)n;
    cmdHead = nh;
  }
  portEXIT_CRITICAL(&protoMux);
  return ok;
}

static bool cmdPop(CmdSlot& out) {
  bool ok = false;
  portENTER_CRITICAL(&protoMux);
  if (cmdTail != cmdHead) {
    out = cmdQ[cmdTail];
    memset(&cmdQ[cmdTail], 0, sizeof(CmdSlot));
    cmdTail = (cmdTail + 1) % CMDQ_N;
    ok = true;
  }
  portEXIT_CRITICAL(&protoMux);
  return ok;
}

static void bleSend(NimBLECharacteristic* c, const uint8_t* d, size_t n) {
  if (!bleConnected || !c || n == 0) return;
  size_t maxn = bleMtu > 3 ? (size_t)(bleMtu - 3) : 20;
  if (n > maxn) n = maxn;
  c->setValue(d, n);
  c->notify();
}
static void sendResp(const char* s) { bleSend(chCmd, (const uint8_t*)s, strlen(s)); }
static void respOk(const char* cmd, const char* extra = nullptr) {
  char b[96];
  if (extra) snprintf(b, sizeof(b), "OK:%s:%s", cmd, extra);
  else snprintf(b, sizeof(b), "OK:%s", cmd);
  sendResp(b);
}
static void respErr(const char* cmd, const char* code) {
  char b[64];
  snprintf(b, sizeof(b), "ERR:%s:%s", code, cmd);
  sendResp(b);
}

// ---------- Screen on/off ----------
static void screenSet(bool on) {
  G.screenOff = !on;
  if (otaDisplay) otaDisplay->ssd1306_command(on ? SSD1306_DISPLAYON : SSD1306_DISPLAYOFF);
  if (on) wakeUp();
  statusDirty = true;
}

// ---------- Live frame stream ----------
static uint8_t asmBuf[FRAME_BYTES], showBuf[FRAME_BYTES];
static volatile bool frameReady = false;
static bool streamHasFrame = false;
static bool asmActive = false, haveLastSeq = false;
static uint16_t asmFill = 0;
static uint8_t asmSeq = 0, lastSeq = 0;
static volatile uint32_t streamLastFrameAt = 0;

static void streamStart(uint32_t now) {
  musicStop();   // the live stream owns the screen
  asmActive = false;
  asmFill = 0;
  haveLastSeq = false;
  frameReady = false;
  streamHasFrame = false;
  streamLastFrameAt = now;
  G.streaming = true;
  screen = SCR_STREAM;
  if (G.screenOff) screenSet(true);
  wakeUp();
  statusDirty = true;
}

static void streamStop(const char* why) {
  if (!G.streaming) return;
  G.streaming = false;
  asmActive = false;
  frameReady = false;
  streamHasFrame = false;
  if (screen == SCR_STREAM) screen = SCR_HOME;
  char b[40];
  snprintf(b, sizeof(b), "EVT:STREAM_STOP:%s", why);
  sendResp(b);
  statusDirty = true;
}

// Copies a pending frame into the display buffer. Returns true if the screen needs a refresh.
static bool streamTakeFrame(uint8_t* dst) {
  bool got = false;
  portENTER_CRITICAL(&protoMux);
  if (frameReady) {
    memcpy(dst, showBuf, FRAME_BYTES);
    frameReady = false;
    got = true;
  }
  portEXIT_CRITICAL(&protoMux);
  return got;
}

static void streamPump(uint32_t now) {
  if (G.streamStopReq) {
    G.streamStopReq = false;
    streamStop("DEVICE");
  }
  if (G.streaming && now - streamLastFrameAt > STREAM_TIMEOUT_MS) streamStop("TIMEOUT");   // offline fallback
}

// ---------- OTA core (BLE OTA) ----------
enum OtaState : uint8_t { OTA_IDLE, OTA_RX };
struct ImgCheck {
  uint8_t hdr[OTA_HDR_BYTES];
  uint16_t fill;
  bool hdrOk;
  TagScan tag;
};
static ImgCheck img;
static OtaState otaState = OTA_IDLE;
static uint32_t otaTotal = 0, otaCrcExp = 0, otaCrcRun = 0, otaWritten = 0, otaLastRx = 0, otaLastAck = 0;
static uint16_t otaExpSeq = 0, otaPktsSinceAck = 0, otaChunk = 0;
static bool otaNakSent = false;
static uint32_t battLowSince = 0;

struct OtaSlot { uint16_t len; uint8_t d[OTA_MAX_PKT]; };
static OtaSlot otaRing[OTA_RING_SLOTS];
static volatile uint8_t otaHead = 0, otaTail = 0;
static volatile bool otaOverflow = false;
struct OtaCtl { uint8_t len; uint8_t d[40]; };
static OtaCtl otaCtl[4];
static volatile uint8_t ocHead = 0, ocTail = 0;

static inline bool otaActive() { return otaState != OTA_IDLE; }
static inline bool battOkOta() { return G.batteryPct < 0 || G.batteryPct >= BAT_MIN_OTA_PCT; }

static bool otaPush(const uint8_t* d, size_t n) {
  if (n == 0 || n > OTA_MAX_PKT) return false;
  bool ok;
  portENTER_CRITICAL(&protoMux);
  uint8_t nh = (otaHead + 1) % OTA_RING_SLOTS;
  ok = (nh != otaTail);
  if (ok) {
    otaRing[otaHead].len = (uint16_t)n;
    memcpy(otaRing[otaHead].d, d, n);
    otaHead = nh;
  }
  portEXIT_CRITICAL(&protoMux);
  return ok;
}
static bool otaPop(OtaSlot& out) {
  bool ok = false;
  portENTER_CRITICAL(&protoMux);
  if (otaTail != otaHead) {
    out = otaRing[otaTail];
    otaTail = (otaTail + 1) % OTA_RING_SLOTS;
    ok = true;
  }
  portEXIT_CRITICAL(&protoMux);
  return ok;
}
static void otaRingClear() {
  portENTER_CRITICAL(&protoMux);
  otaTail = otaHead;
  portEXIT_CRITICAL(&protoMux);
}
static bool ctlPush(const uint8_t* d, size_t n) {
  if (n == 0 || n > sizeof(otaCtl[0].d)) return false;
  bool ok;
  portENTER_CRITICAL(&protoMux);
  uint8_t nh = (ocHead + 1) % 4;
  ok = (nh != ocTail);
  if (ok) {
    otaCtl[ocHead].len = (uint8_t)n;
    memcpy(otaCtl[ocHead].d, d, n);
    ocHead = nh;
  }
  portEXIT_CRITICAL(&protoMux);
  return ok;
}
static bool ctlPop(OtaCtl& out) {
  bool ok = false;
  portENTER_CRITICAL(&protoMux);
  if (ocTail != ocHead) {
    out = otaCtl[ocTail];
    ocTail = (ocTail + 1) % 4;
    ok = true;
  }
  portEXIT_CRITICAL(&protoMux);
  return ok;
}

static void imgReset() {
  img.fill = 0;
  img.hdrOk = false;
  img.tag = TagScan();
}

// ESP image header: magic 0xE9, chip id at +12 (ESP32-C3 = 5), esp_app_desc_t magic at +32
static uint8_t imgValidateHeader(const uint8_t* h) {
  if (h[0] != 0xE9) return OE_BAD_HDR;
  if (rd16(h + 12) != 5) return OE_BAD_HDR;
  if (rd32(h + 32) != 0xABCD5432UL) return OE_BAD_HDR;
  return OE_NONE;
}

// Scans for the identity tag, validates the header once the first OTA_HDR_BYTES are in,
// then writes everything to flash through the Update library.
static uint8_t imgFeed(ImgCheck& c, const uint8_t* d, size_t n) {
  tagFeed(c.tag, d, n);
  if (!c.hdrOk) {
    size_t need = OTA_HDR_BYTES - c.fill;
    size_t take = n < need ? n : need;
    memcpy(c.hdr + c.fill, d, take);
    c.fill += (uint16_t)take;
    if (c.fill < OTA_HDR_BYTES) return OE_NONE;
    uint8_t e = imgValidateHeader(c.hdr);
    if (e) return e;
    c.hdrOk = true;
    if (Update.write(c.hdr, OTA_HDR_BYTES) != OTA_HDR_BYTES) return OE_FLASH;
    d += take;
    n -= take;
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
static void otaSendErr(uint8_t code) { otaNotify(0x8E, &code, 1); }

static void otaAbort(uint8_t code, bool notify) {
  if (otaState != OTA_IDLE || Update.isRunning()) Update.abort();
  otaState = OTA_IDLE;
  G.bleOta = false;
  otaRingClear();
  otaOverflow = false;
  if (notify && code) otaSendErr(code);
  showPopup("OTA ABORTED", 2500);
  statusDirty = true;
}

static void otaSendAck() {
  uint8_t r[6];
  r[0] = otaExpSeq & 0xFF;
  r[1] = otaExpSeq >> 8;
  r[2] = otaWritten & 0xFF;
  r[3] = (otaWritten >> 8) & 0xFF;
  r[4] = (otaWritten >> 16) & 0xFF;
  r[5] = (otaWritten >> 24) & 0xFF;
  otaNotify(0x81, r, 6);
  otaLastAck = millis();
  otaPktsSinceAck = 0;
}

static void otaBegin(const uint8_t* p, size_t n) {
  if (otaState != OTA_IDLE) return otaSendErr(OE_BUSY);
  if (n < 30 || memcmp(p + 1, "ADIO", 4) != 0 || p[5] != OTA_PROTO_VER) return otaSendErr(OE_BAD_HDR);
  if (G.streaming) return otaSendErr(OE_STREAM);
  if (cleanActive || wifiOtaUploading) return otaSendErr(OE_BUSY);
  if (!battOkOta()) return otaSendErr(OE_BATT);
  uint32_t total = rd32(p + 6), crc = rd32(p + 10);
  char ver[17];
  memcpy(ver, p + 14, 16);
  ver[16] = 0;
  const esp_partition_t* nxt = esp_ota_get_next_update_partition(NULL);
  if (!nxt || total < OTA_MIN_SIZE || total > nxt->size) return otaSendErr(OE_SIZE);
  if (semver(ver) < semver(FW_VERSION)) return otaSendErr(OE_VERSION);
  if (G.wifiOn) wifiStop();   // free radio time and RAM for the transfer
  if (!Update.begin(total, U_FLASH)) return otaSendErr(OE_FLASH);
  imgReset();
  otaTotal = total;
  otaCrcExp = crc;
  otaCrcRun = 0xFFFFFFFFUL;
  otaWritten = 0;
  otaExpSeq = 0;
  otaPktsSinceAck = 0;
  otaNakSent = false;
  otaOverflow = false;
  otaRingClear();
  uint16_t att = bleMtu > 3 ? (uint16_t)(bleMtu - 3) : 20;
  if (att > OTA_MAX_PKT) att = OTA_MAX_PKT;
  otaChunk = att - 2;   // minus the 2 byte sequence header
  otaState = OTA_RX;
  G.bleOta = true;
  otaLastRx = millis();
  otaLastAck = otaLastRx;
  battLowSince = 0;
  uint8_t r[3] = {(uint8_t)(otaChunk & 0xFF), (uint8_t)(otaChunk >> 8), OTA_WINDOW};
  otaNotify(0x80, r, 3);
  showPopup("UPDATING...", 60000);
  statusDirty = true;
}

static void otaFinish(uint32_t now) {
  if (otaState != OTA_RX) return otaSendErr(OE_BAD_CMD);
  if (otaWritten != otaTotal || !img.hdrOk) return otaAbort(OE_INCOMPLETE, true);
  if ((otaCrcRun ^ 0xFFFFFFFFUL) != otaCrcExp) return otaAbort(OE_CRC, true);
  if (!img.tag.found) return otaAbort(OE_TAG, true);
  if (!Update.end(true)) return otaAbort(OE_FLASH, true);   // commits and selects the new boot slot
  otaState = OTA_IDLE;
  G.bleOta = false;
  otaNotify(0x82, nullptr, 0);
  showPopup("UPDATED - REBOOT", 3000);
  rebootAt = now + 1500;
  statusDirty = true;
}

static void otaPump(uint32_t now) {
  if (otaOverflow && otaState == OTA_RX) otaAbort(OE_OVERFLOW, true);
  OtaSlot s;
  while (otaState == OTA_RX && otaPop(s)) {
    if (s.len < 3) continue;
    uint16_t seq = rd16(s.d);
    int16_t diff = (int16_t)(seq - otaExpSeq);
    if (diff < 0) continue;   // duplicate
    if (diff > 0) {           // gap: ask the app to rewind
      if (!otaNakSent) {
        uint8_t r[2] = {(uint8_t)(otaExpSeq & 0xFF), (uint8_t)(otaExpSeq >> 8)};
        otaNotify(0x8F, r, 2);
        otaNakSent = true;
      }
      continue;
    }
    otaNakSent = false;
    const uint8_t* pl = s.d + 2;
    size_t pn = s.len - 2;
    if (otaWritten + pn > otaTotal) {
      otaAbort(OE_SIZE, true);
      break;
    }
    otaCrcRun = crc32Update(otaCrcRun, pl, pn);
    uint8_t e = imgFeed(img, pl, pn);
    if (e) {
      otaAbort(e, true);
      break;
    }
    otaWritten += pn;
    otaExpSeq++;
    otaLastRx = now;
    if (++otaPktsSinceAck >= OTA_ACK_EVERY || otaWritten == otaTotal) otaSendAck();
    esp_task_wdt_reset();
  }
  if (otaState == OTA_IDLE) otaRingClear();   // drop stray data

  OtaCtl c;
  while (ctlPop(c)) {
    switch (c.d[0]) {
      case 0x01: otaBegin(c.d, c.len); break;
      case 0x02: otaFinish(now); break;
      case 0x03: {
        if (otaState != OTA_IDLE) otaAbort(0, false);
        otaNotify(0x83, nullptr, 0);
        break;
      }
      case 0x04:
        if (otaState == OTA_RX) {
          otaSendAck();
        } else {
          uint8_t z = 0;
          otaNotify(0x84, &z, 1);
        }
        break;
      default: otaSendErr(OE_BAD_CMD); break;
    }
  }

  if (otaState == OTA_RX) {
    if (now - otaLastRx > OTA_RX_TIMEOUT_MS) {
      otaAbort(OE_TIMEOUT, true);
    } else {
#if BATTERY_MONITOR
      if (G.voltage > 0.1f && G.voltage < BATT_ABORT_V) {
        if (!battLowSince) battLowSince = now;
        else if (now - battLowSince > BATT_ABORT_MS) otaAbort(OE_BATT_DROP, true);
        return;
      }
#endif
      battLowSince = 0;
      if (now - otaLastAck > 500 && otaWritten < otaTotal) otaSendAck();   // re-sync after a lost ACK
    }
  }
}

// ---------- Storage manager ----------
static const esp_partition_t* cleanPart = nullptr;
static uint32_t cleanOff = 0, cleanSize = 0;
static char storJson[720];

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
  return slotConfirmed && standbyHasImage(standby) && !G.streaming && !otaActive() && !wifiOtaUploading && !cleanActive;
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
      if (count >= 10 || j.n + strlen(path) * 2 + 40 > j.cap - 40) {
        more = true;
        break;
      }
      j.add("%s{\"p\":", count ? "," : "");
      j.str(path);
      j.add(",\"s\":%u}", (unsigned)f.size());
      count++;
    }
    f = d.openNextFile();
  }
}

static const char* buildStorageJson() {
  JBuf j = {storJson, sizeof(storJson), 0, false};
  const esp_partition_t* run = esp_ota_get_running_partition();
  const esp_partition_t* nxt = esp_ota_get_next_update_partition(NULL);
  size_t total = LittleFS.totalBytes(), used = LittleFS.usedBytes();
  bool fsOk = total > 0;
  j.add("{\"flash\":{\"chip\":%u,\"slot\":%u,\"sketch\":%u,\"sketchFree\":%u},", (unsigned)ESP.getFlashChipSize(),
        (unsigned)(run ? run->size : 0), (unsigned)ESP.getSketchSize(), (unsigned)ESP.getFreeSketchSpace());
  j.add("\"heap\":{\"free\":%u,\"min\":%u},", (unsigned)ESP.getFreeHeap(), (unsigned)ESP.getMinFreeHeap());
  j.add("\"ota\":{\"active\":\"%s\",\"standby\":\"%s\",\"standbyUsed\":%s,\"state\":\"%s\",\"confirmed\":%s,\"canClean\":%s},",
        run ? run->label : "?", nxt ? nxt->label : "?", standbyHasImage(nxt) ? "true" : "false", otaImgStateName(run),
        slotConfirmed ? "true" : "false", cleanAllowed(nxt) ? "true" : "false");
  j.add("\"fs\":{\"ok\":%s,\"total\":%u,\"used\":%u,\"free\":%u,\"files\":[", fsOk ? "true" : "false", (unsigned)total,
        (unsigned)used, (unsigned)(total > used ? total - used : 0));
  int count = 0;
  bool more = false;
  if (fsOk) fsWalk("/", 0, j, count, more);
  j.add("],\"more\":%s}}", more ? "true" : "false");
  if (j.over) snprintf(storJson, sizeof(storJson), "{\"err\":\"overflow\"}");
  return storJson;
}

static bool fsPathOk(const char* p) {
  size_t n = strlen(p);
  if (n < 2 || n > 64 || p[0] != '/') return false;
  if (strstr(p, "..") || strstr(p, "//")) return false;
  for (size_t i = 0; i < n; i++)
    if ((uint8_t)p[i] < 0x20 || (uint8_t)p[i] > 0x7E) return false;
  return true;
}

static void cleanPump() {
  if (!cleanActive) return;
  if (G.streaming || otaActive()) {
    cleanActive = false;
    sendResp("EVT:CLEAN_FAIL");
    return;
  }
  uint32_t n = cleanSize - cleanOff;
  if (n > 16384) n = 16384;   // erase in slices so the loop and watchdog keep running
  if (esp_partition_erase_range(cleanPart, cleanOff, n) != ESP_OK) {
    cleanActive = false;
    sendResp("EVT:CLEAN_FAIL");
    return;
  }
  cleanOff += n;
  esp_task_wdt_reset();
  if (cleanOff >= cleanSize) {
    cleanActive = false;
    sendResp("EVT:CLEAN_DONE");
    statusDirty = true;
    showPopup("OLD SLOT CLEARED", 2000);
  }
}

// ---------- Status ----------
static int buildStatus(char* b, size_t cap) {
  char clk[10];
  formatClock(clk, sizeof(clk), false);
  const char* os = otaActive() ? "rx" : (wifiOtaUploading ? "wifi" : (cleanActive ? "clean" : "idle"));
  uint32_t tmr = (G.timerLeftMs + 999) / 1000;
  return snprintf(b, cap,
                  "{\"v\":\"%s\",\"mode\":\"%s\",\"mood\":\"%s\",\"scr\":%d,\"bat\":%d,\"mv\":%u,\"wifi\":\"%s\","
                  "\"ip\":\"%s\",\"strm\":%d,\"ota\":\"%s\",\"heap\":%u,\"up\":%u,\"mute\":%d,\"lock\":%d,"
                  "\"tmr\":%u,\"run\":%d,\"clk\":\"%s\",\"auth\":%d}",
                  FW_VERSION, SCREEN_NAMES[screen], MOOD_NAMES[G.mood < MOOD_COUNT ? G.mood : MOOD_IDLE],
                  G.screenOff ? 0 : 1, G.batteryPct, (unsigned)(G.voltage * 1000.0f), G.wifiOn ? "AP" : "OFF",
                  G.wifiOn ? "192.168.4.1" : "", G.streaming ? 1 : 0, os, (unsigned)ESP.getFreeHeap(),
                  (unsigned)(millis() / 1000UL), G.mute ? 1 : 0, G.keyLock ? 1 : 0, (unsigned)tmr,
                  G.timerRunning ? 1 : 0, clk, authed ? 1 : 0);
}

static void publishStatus() {
  static char b[256];
  int n = buildStatus(b, sizeof(b));
  if (n <= 0 || (size_t)n >= sizeof(b)) return;
  if (chStat) chStat->setValue((const uint8_t*)b, (size_t)n);
  if (authed) bleSend(chStat, (const uint8_t*)b, (size_t)n);
  lastStatusAt = millis();
  statusDirty = false;
}

// ---------- Command parser ----------
static bool busyFlash() { return otaActive() || cleanActive || wifiOtaUploading; }


// ---------- file upload to LittleFS (notes, boot.bin, anim.bin) ----------
// FILE:BEGIN:<name>:<size>  then FILE:DATA:<hex> (up to 48 bytes each), FILE:END:<crc32 hex>, FILE:ABORT
// The app waits for the OK of every command (the command queue is only 8 deep).
static File upFile;
static bool upOpen = false;
static char upName[32] = "";
static uint32_t upSize = 0, upGot = 0, upCrc = 0xFFFFFFFFUL, upLast = 0;
#define UP_TMP "/up.tmp"

static void upAbort() {
  if (upOpen) {
    upFile.close();
    LittleFS.remove(UP_TMP);
  }
  upOpen = false;
}

static bool upNameOk(const char* n, uint32_t size) {
  size_t L = strlen(n);
  if (L < 1 || L > 24) return false;
  for (size_t i = 0; i < L; i++) {
    char c = n[i];
    if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.')) return false;
  }
  if (n[0] == '.') return false;
  if (strcasecmp(n, "boot.bin") == 0) return size == 1024;
  if (strcasecmp(n, "anim.bin") == 0) return size >= 1024 && size <= 32768 && size % 1024 == 0;
  if (L > 4 && strcasecmp(n + L - 4, ".txt") == 0) return size >= 1 && size <= 4096;
  return false;
}

static int hexVal(char c) {
  if (c >= '0' && c <= '9') return c - '0';
  if (c >= 'a' && c <= 'f') return c - 'a' + 10;
  if (c >= 'A' && c <= 'F') return c - 'A' + 10;
  return -1;
}

static int telRssi() {
  int8_t r = 0;
  if (bleConnected && ble_gap_conn_rssi(bleConnId, &r) == 0) return (int)r;
  return 0;
}

// ---------- Telemetry (1.3.0) ----------
// The app keeps it alive with MON:ON every few seconds (a lease). It stops by itself when the lease runs out,
// when the app says MON:OFF, while the pet sleeps (one last packet with sl=1), and during OTA, streaming or uploads.
#define TEL_T1 0x01
#define TEL_T2 0x02
#define TEL_T3 0x04
#define TEL_T4 0x08
static uint32_t telLeaseUntil = 0;     // 0 = off
static uint8_t telPend = 0;            // packets waiting to go out, one per loop pass
static uint32_t telNextAt = 0, telSysAt = 0, telLastSend = 0;
static uint8_t telFilePage = 0, telFilePages = 1;
static bool telAsleepSent = false;

static bool telOn() { return telLeaseUntil != 0; }
static bool telBusy() { return otaActive() || G.streaming || G.bleOta || upOpen || cleanActive || wifiOtaUploading; }
static bool telAsleep() { return G.screenOff || G.mood == MOOD_SLEEP; }

// Telemetry rides on the CMD notifications as "TEL:<json>" (no new GATT characteristic, so a phone with a cached
// service table keeps working after the firmware update). The app splits it off before the command handlers.
static void telSendBuf(const char* b, int n) {
  if (n <= 0 || !bleConnected) return;
  if (bleMtu < (uint16_t)(n + 4 + 3)) return;   // never send a cut-off JSON
  char o[244];
  memcpy(o, "TEL:", 4);
  memcpy(o + 4, b, (size_t)n);
  bleSend(chCmd, (const uint8_t*)o, (size_t)n + 4);
}

static void telStart(uint32_t now) {
  telLeaseUntil = now + TEL_LEASE_MS;
  if (!telLeaseUntil) telLeaseUntil = 1;
}

static void telKick(uint32_t now) {   // MON:ON arrived: first full set right away
  bool wasOn = telOn();
  telStart(now);
  if (!wasOn) {
    telPend = TEL_T1 | TEL_T2 | TEL_T3 | TEL_T4;
    telFilePage = 0;
    telNextAt = now + TEL_PERIOD_MS;
    telSysAt = now + TEL_SYS_PERIOD_MS;
    telAsleepSent = false;
  }
}

static void telLoop(uint32_t now) {
  if (!telOn()) return;
  if (!authed || !bleConnected || (int32_t)(now - telLeaseUntil) >= 0) {
    telLeaseUntil = 0;
    telPend = 0;
    return;
  }
  if (telBusy()) return;
  bool asleep = telAsleep();
  if (asleep) {   // pause polling while the pet sleeps: one last IO packet tells the app why
    if (!telAsleepSent) {
      char b[236];
      telSendBuf(b, telBuildIo(b, sizeof(b), now, true));
      telAsleepSent = true;
      telPend = 0;
    }
    return;
  }
  if (telAsleepSent) {   // woke up: resume with a full set
    telAsleepSent = false;
    telPend = TEL_T1 | TEL_T2 | TEL_T3 | TEL_T4;
    telFilePage = 0;
    telNextAt = now;
    telSysAt = now + TEL_SYS_PERIOD_MS;
  }
  if ((int32_t)(now - telNextAt) >= 0) {
    telNextAt = now + TEL_PERIOD_MS;
    telPend |= TEL_T1 | TEL_T2;
  }
  if ((int32_t)(now - telSysAt) >= 0) {
    telSysAt = now + TEL_SYS_PERIOD_MS;
    telPend |= TEL_T3 | TEL_T4;
    telFilePage = 0;
  }
  if (T.ioChanged) {
    T.ioChanged = false;
    telPend |= TEL_T2;   // pin changed: instant event
  }
  if (!telPend || now - telLastSend < 30) return;
  char b[236];
  int n = 0;
  if (telPend & TEL_T2) {
    telPend &= ~TEL_T2;
    n = telBuildIo(b, sizeof(b), now, false);
  } else if (telPend & TEL_T1) {
    telPend &= ~TEL_T1;
    n = telBuildLive(b, sizeof(b), now, telRssi(), (unsigned)bleMtu);
  } else if (telPend & TEL_T3) {
    telPend &= ~TEL_T3;
    n = telBuildSys(b, sizeof(b));
  } else if (telPend & TEL_T4) {
    n = telBuildFiles(b, sizeof(b), telFilePage, telFilePages);
    if (++telFilePage >= telFilePages) telPend &= ~TEL_T4;
  }
  telLastSend = now;
  telSendBuf(b, n);
}

static void execCommand(char* s) {
  size_t L = strlen(s);
  while (L && (s[L - 1] == '\r' || s[L - 1] == '\n')) s[--L] = 0;
  uint32_t now = millis();

  if (eqCI(s, "HELLO")) {
    char b[80];
    snprintf(b, sizeof(b), "%s:%s:%d:%d", FW_ID_TAG, FW_VERSION, OTA_PROTO_VER, authed ? 1 : 0);
    respOk("HELLO", b);
    return;
  }
  if (startsCI(s, "AUTH:")) {
    if (authLockUntil && !reached(now, authLockUntil)) return respErr("AUTH", "LOCKED");
    if (ctEq(s + 5, APP_SECRET)) {
      authed = true;
      authFails = 0;
      authLockUntil = 0;
      respOk("AUTH");
      showPopup("APP LINKED");
      statusDirty = true;
    } else if (++authFails >= AUTH_MAX_FAILS) {
      authFails = 0;
      authLockUntil = now + AUTH_LOCKOUT_MS;
      if (!authLockUntil) authLockUntil = 1;
      respErr("AUTH", "LOCKED");
      if (bleSrv) bleSrv->disconnect(bleConnId);
    } else {
      respErr("AUTH", "DENIED");
    }
    return;
  }
  if (!authed) return respErr("CMD", "AUTH");

  if (startsCI(s, "MOOD:")) {
    if (G.streaming) return respErr("MOOD", "BUSY_STREAM");
    if (!applyMood(String(s + 5))) return respErr("MOOD", "BAD_ARG");
    respOk("MOOD", s + 5);
    statusDirty = true;
    return;
  }
  if (startsCI(s, "EMO:")) {                       // EMO:<NAME>[:seconds]  one of the 15 emotions, EMO:OFF back to normal
    if (G.streaming) return respErr("EMO", "BUSY_STREAM");
    if (busyFlash()) return respErr("EMO", "BUSY_OTA");
    char nm[16];
    uint32_t secs = 60;                           // held for a minute unless told otherwise (0 = about a day)
    const char* a = s + 4;
    const char* colon = strchr(a, ':');
    size_t n = colon ? (size_t)(colon - a) : strlen(a);
    if (n == 0 || n >= sizeof(nm)) return respErr("EMO", "BAD_ARG");
    memcpy(nm, a, n);
    nm[n] = 0;
    if (colon) {
      char* end = nullptr;
      long v = strtol(colon + 1, &end, 10);
      if (end == colon + 1 || *end || v < 0 || v > 86400) return respErr("EMO", "BAD_ARG");
      secs = v == 0 ? 86400UL : (uint32_t)v;
    }
    if (eqCI(nm, "OFF")) {
      G.mood = MOOD_IDLE;
      respOk("EMO", "OFF");
      statusDirty = true;
      return;
    }
    int idx = emoFind(nm);
    if (idx < 0) return respErr("EMO", "BAD_ARG");
    wakeUp();
    screen = SCR_HOME;
    setMood((Mood)(MOOD_E_ANGRY + idx), secs * 1000UL);
    respOk("EMO", EMO_NAMES[idx]);
    statusDirty = true;
    return;
  }
  if (startsCI(s, "BRIGHT:")) {                    // BRIGHT:<5-100>  OLED brightness in percent
    char* end = nullptr;
    long v = strtol(s + 7, &end, 10);
    if (end == s + 7 || *end || v < 5 || v > 100) return respErr("BRIGHT", "BAD_ARG");
    G.userContrast = (uint8_t)(16 + (v * (0xCF - 16)) / 100);
    if (otaDisplay && !G.dimmed && !G.screenOff) {
      otaDisplay->ssd1306_command(SSD1306_SETCONTRAST);
      otaDisplay->ssd1306_command(G.userContrast);
    }
    respOk("BRIGHT", s + 7);
    return;
  }
  if (eqCI(s, "BOOT")) {                           // replay the boot animation (the main loop plays it)
    if (G.streaming) return respErr("BOOT", "BUSY_STREAM");
    if (busyFlash()) return respErr("BOOT", "BUSY_OTA");
    G.bootReplay = true;
    respOk("BOOT");
    return;
  }
  if (startsCI(s, "MODE:")) {
    if (G.streaming) return respErr("MODE", "BUSY_STREAM");
    if (busyFlash()) return respErr("MODE", "BUSY_OTA");
    const char* a = s + 5;
    if (eqCI(a, "HOME") || eqCI(a, "PET")) screen = SCR_HOME;
    else if (eqCI(a, "MENU")) {
      screen = SCR_MENU;
      menuIdx = 0;
    } else return respErr("MODE", "BAD_ARG");
    wakeUp();
    respOk("MODE", a);
    statusDirty = true;
    return;
  }
  if (startsCI(s, "TEXT:")) {
    char t[61];
    sanitizeText(t, sizeof(t), s + 5);
    if (!t[0]) return respErr("TEXT", "BAD_ARG");
    wakeUp();
    if (!G.streaming) screen = SCR_HOME;
    showPopup(t, 5000);
    respOk("TEXT", t);
    return;
  }
  if (startsCI(s, "SLEEP:")) {
    char a = s[6];
    if ((a != '0' && a != '1') || s[7]) return respErr("SLEEP", "BAD_ARG");
    screenSet(a == '0');
    respOk("SLEEP", a == '1' ? "1" : "0");
    return;
  }
  if (startsCI(s, "TIME:")) {
    char* end = nullptr;
    unsigned long ep = strtoul(s + 5, &end, 10);
    long tz = 0;
    if (end == s + 5 || ep < 1600000000UL) return respErr("TIME", "BAD_ARG");
    if (*end == ':') tz = strtol(end + 1, nullptr, 10);
    if (tz < -840 || tz > 840) return respErr("TIME", "BAD_ARG");
    G.clockEpoch = (uint32_t)ep;
    G.clockMs = now;
    G.clockTz = (int16_t)tz;
    G.clockSet = true;
    respOk("TIME");
    return;
  }
  if (startsCI(s, "TMAP:")) {
    const char* a = s + 5;
    if (eqCI(a, "GET")) {
      char b[240];
      int n = tmapJson(b, sizeof(b));
      if (n <= 0 || bleMtu < (uint16_t)(n + 3)) return respErr("TMAP", "MTU");
      bleSend(chCmd, (const uint8_t*)b, (size_t)n);
      return;
    }
    if (busyFlash() || upOpen) return respErr("TMAP", "BUSY_OTA");
    if (eqCI(a, "RESET")) {
      if (!tmapReset()) return respErr("TMAP", "FAIL");
      return respOk("TMAP", "RESET");
    }
    if (startsCI(a, "SET:")) {
      char slot[20];
      const char* sp = a + 4;
      const char* colon = strchr(sp, ':');
      if (!colon || (size_t)(colon - sp) >= sizeof(slot)) return respErr("TMAP", "BAD_ARG");
      memcpy(slot, sp, (size_t)(colon - sp));
      slot[colon - sp] = 0;
      int si = tmapFindSlot(slot);
      int ai = tmapFindAction(colon + 1);
      if (si < 0 || ai < 0) return respErr("TMAP", "BAD_ARG");
      if (!tmapSet(si, ai)) return respErr("TMAP", "FAIL");
      return respOk("TMAP");
    }
    return respErr("TMAP", "BAD_ARG");
  }
  if (startsCI(s, "MUS:")) {
    const char* a = s + 4;
    if (startsCI(a, "PLAY")) {
      const char* t = a + 4;
      if (*t == ':') t++;
      else if (*t) return respErr("MUS", "BAD_ARG");
      if (busyFlash() || upOpen) return respErr("MUS", "BUSY_OTA");
      if (G.streaming) return respErr("MUS", "BUSY_STREAM");
      if (G.screenOff || G.animActive) return respOk("MUS", "SKIP");   // do not wake a sleeping pet for a track change
      musicPlay(t, now);
      return respOk("MUS", "PLAY");
    }
    if (eqCI(a, "PAUSE")) {
      if (!M.on) return respOk("MUS", "IDLE");
      musicPause(now);
      return respOk("MUS", "PAUSE");
    }
    if (eqCI(a, "STOP")) {
      musicStop();
      return respOk("MUS", "STOP");
    }
    if (startsCI(a, "BARS:")) {
      if (M.on) musicBars(a + 5, now);
      return;   // no reply: this one may come many times a second
    }
    return respErr("MUS", "BAD_ARG");
  }
  if (startsCI(s, "MON:")) {
    const char* a = s + 4;
    if (eqCI(a, "ON")) {
      if (bleMtu < 200) return respErr("MON", "MTU");
      telKick(now);
      return respOk("MON", "ON");
    }
    if (eqCI(a, "OFF")) {
      telLeaseUntil = 0;
      telPend = 0;
      return respOk("MON", "OFF");
    }
    if (eqCI(a, "ONCE")) {
      if (bleMtu < 200) return respErr("MON", "MTU");
      telPend = TEL_T1 | TEL_T2 | TEL_T3 | TEL_T4;
      telFilePage = 0;
      if (!telOn()) telStart(now);   // short lease so the queued packets go out, then it lapses
      telLeaseUntil = now + 3000UL;
      telAsleepSent = false;
      return respOk("MON", "ONCE");
    }
    return respErr("MON", "BAD_ARG");
  }
  if (startsCI(s, "CPU:")) {
    long mhz = strtol(s + 4, nullptr, 10);
    if (mhz != 80 && mhz != 160) return respErr("CPU", "BAD_ARG");
    if (busyFlash() || G.streaming) return respErr("CPU", "BUSY_OTA");
    if (!setCpuFrequencyMhz((uint32_t)mhz)) return respErr("CPU", "FAIL");
    char b[8];
    snprintf(b, sizeof(b), "%ld", mhz);
    respOk("CPU", b);
    statusDirty = true;
    return;
  }
  if (eqCI(s, "RESTART")) {
    if (busyFlash() || upOpen) return respErr("RESTART", "BUSY_OTA");
    respOk("RESTART");
    showPopup("RESTARTING...", 1000);
    G.restartAt = now + 600UL;
    if (!G.restartAt) G.restartAt = 1;
    return;
  }
  if (eqCI(s, "GET_STATUS")) {
    publishStatus();
    respOk("GET_STATUS");
    return;
  }
  // ----- study tools -----
  if (startsCI(s, "TIMER:")) {
    const char* a = s + 6;
    if (G.streaming) return respErr("TIMER", "BUSY_STREAM");
    if (startsCI(a, "START")) {
      long m = (a[5] == ':') ? strtol(a + 6, nullptr, 10) : 0;
      if (m < 0 || m > 1440) return respErr("TIMER", "BAD_ARG");
      timerStart((uint32_t)m);
      screen = SCR_HOME;
    } else if (eqCI(a, "PAUSE")) timerPause();
    else if (eqCI(a, "RESET")) timerReset();
    else return respErr("TIMER", "BAD_ARG");
    respOk("TIMER");
    statusDirty = true;
    return;
  }
  if (startsCI(s, "ALARM:")) {
    char* end = nullptr;
    long m = strtol(s + 6, &end, 10);
    if (end == s + 6 || m < 0 || m > 1440) return respErr("ALARM", "BAD_ARG");
    alarmSetMinutes((uint32_t)m);
    showPopup(m > 0 ? "ALARM SET" : "ALARM OFF");
    respOk("ALARM");
    return;
  }
  if (startsCI(s, "MUTE:") || startsCI(s, "KEYLOCK:")) {
    bool isMute = startsCI(s, "MUTE:");
    char a = s[isMute ? 5 : 8];
    if ((a != '0' && a != '1') || s[isMute ? 6 : 9]) return respErr(isMute ? "MUTE" : "KEYLOCK", "BAD_ARG");
    if (isMute) G.mute = (a == '1');
    else G.keyLock = (a == '1');
    respOk(isMute ? "MUTE" : "KEYLOCK", a == '1' ? "1" : "0");
    statusDirty = true;
    return;
  }

  // ----- Wi-Fi backup (fixed ECHO-BOT access point, credentials never taken from the app) -----
  if (startsCI(s, "WIFI:ON")) {
    if (G.streaming) return respErr("WIFI", "BUSY_STREAM");
    if (busyFlash()) return respErr("WIFI", "BUSY_OTA");
    if (!battOkWifi()) return respErr("WIFI", "BATT_LOW");
    if (!G.wifiOn) wifiStart();
    if (!G.wifiOn) return respErr("WIFI", "FAIL");
    respOk("WIFI_ON", "192.168.4.1");
    return;
  }
  if (eqCI(s, "WIFI:OFF")) {
    if (G.streaming) return respErr("WIFI", "BUSY_STREAM");
    if (wifiOtaUploading) return respErr("WIFI", "BUSY_OTA");
    if (G.wifiOn) wifiStop();
    respOk("WIFI_OFF");
    return;
  }

  // ----- stream -----
  if (eqCI(s, "STREAM_START")) {
    if (busyFlash()) return respErr("STREAM_START", "BUSY_OTA");
    if (!G.streaming) streamStart(now);
    respOk("STREAM_START");
    return;
  }
  if (eqCI(s, "STREAM_STOP")) {
    streamStop("APP");
    respOk("STREAM_STOP");
    return;
  }

  // ----- storage -----
  if (eqCI(s, "GET_STORAGE")) {
    const char* j = buildStorageJson();
    size_t n = strlen(j);
    if (chStor) chStor->setValue((const uint8_t*)j, n);
    char b[24];
    snprintf(b, sizeof(b), "%u", (unsigned)n);
    respOk("GET_STORAGE", b);   // the app now reads the STORAGE characteristic
    return;
  }
  if (eqCI(s, "CLEAN_OLD_OTA")) {
    if (G.streaming) return respErr("CLEAN_OLD_OTA", "BUSY_STREAM");
    if (busyFlash()) return respErr("CLEAN_OLD_OTA", "BUSY_OTA");
    if (!battOkOta()) return respErr("CLEAN_OLD_OTA", "BATT_LOW");
    if (!slotConfirmed) return respErr("CLEAN_OLD_OTA", "NOT_CONFIRMED");
    const esp_partition_t* nxt = esp_ota_get_next_update_partition(NULL);
    if (!nxt || !standbyHasImage(nxt)) return respErr("CLEAN_OLD_OTA", "NO_IMAGE");
    cleanPart = nxt;
    cleanOff = 0;
    cleanSize = nxt->size;
    cleanActive = true;
    statusDirty = true;
    respOk("CLEAN_OLD_OTA", "STARTED");
    return;
  }
  if (startsCI(s, "DELETE_FILE:")) {
    const char* p = s + 12;
    if (G.streaming) return respErr("DELETE_FILE", "BUSY_STREAM");
    if (busyFlash()) return respErr("DELETE_FILE", "BUSY_OTA");
    if (LittleFS.totalBytes() == 0) return respErr("DELETE_FILE", "NO_FS");
    if (!fsPathOk(p)) return respErr("DELETE_FILE", "BAD_ARG");
    if (!LittleFS.exists(p)) return respErr("DELETE_FILE", "NOT_FOUND");
    bool isDir;
    {
      File f = LittleFS.open(p);
      isDir = f && f.isDirectory();
    }
    bool ok = isDir ? LittleFS.rmdir(p) : LittleFS.remove(p);
    if (ok) respOk("DELETE_FILE");
    else respErr("DELETE_FILE", "FAIL");
    statusDirty = true;
    return;
  }
  // ----- 1.2.0 -----
  if (startsCI(s, "FILE:")) {
    const char* a = s + 5;
    if (G.streaming) return respErr("FILE", "BUSY_STREAM");
    if (busyFlash()) return respErr("FILE", "BUSY_OTA");
    if (LittleFS.totalBytes() == 0) return respErr("FILE", "NO_FS");
    if (startsCI(a, "BEGIN:")) {
      upAbort();
      char name[32];
      const char* p = a + 6;
      const char* colon = strchr(p, ':');
      if (!colon || colon - p >= (int)sizeof(name)) return respErr("FILE_BEGIN", "BAD_ARG");
      memcpy(name, p, colon - p);
      name[colon - p] = '\0';
      uint32_t size = (uint32_t)strtoul(colon + 1, nullptr, 10);
      if (!upNameOk(name, size)) return respErr("FILE_BEGIN", "BAD_ARG");
      char path[40];
      snprintf(path, sizeof(path), "/%s", name);
      size_t have = 0;
      if (LittleFS.exists(path)) {
        File o = LittleFS.open(path, "r");
        if (o) have = o.size();
      }
      size_t free_ = LittleFS.totalBytes() - LittleFS.usedBytes() + have;
      if (free_ < (size_t)size + 6144) return respErr("FILE_BEGIN", "NO_SPACE");   // keep some room for the system
      upFile = LittleFS.open(UP_TMP, "w");
      if (!upFile) return respErr("FILE_BEGIN", "FAIL");
      upOpen = true;
      strncpy(upName, name, sizeof(upName) - 1);
      upName[sizeof(upName) - 1] = '\0';
      upSize = size;
      upGot = 0;
      upCrc = 0xFFFFFFFFUL;
      upLast = now;
      respOk("FILE_BEGIN");
      return;
    }
    if (startsCI(a, "DATA:")) {
      if (!upOpen) return respErr("FILE_DATA", "NO_FILE");
      const char* h = a + 5;
      size_t hl = strlen(h);
      if (hl == 0 || (hl & 1) || hl > 96) return respErr("FILE_DATA", "BAD_ARG");
      uint8_t buf[48];
      size_t n = hl / 2;
      for (size_t i = 0; i < n; i++) {
        int hi = hexVal(h[2 * i]), lo = hexVal(h[2 * i + 1]);
        if (hi < 0 || lo < 0) return respErr("FILE_DATA", "BAD_ARG");
        buf[i] = (uint8_t)(hi * 16 + lo);
      }
      if (upGot + n > upSize) {
        upAbort();
        return respErr("FILE_DATA", "TOO_BIG");
      }
      if (upFile.write(buf, n) != n) {
        upAbort();
        return respErr("FILE_DATA", "FAIL");
      }
      upCrc = crc32Update(upCrc, buf, n);
      upGot += n;
      upLast = now;
      char b[12];
      snprintf(b, sizeof(b), "%u", (unsigned)upGot);
      respOk("FILE_DATA", b);
      return;
    }
    if (startsCI(a, "END:")) {
      if (!upOpen) return respErr("FILE_END", "NO_FILE");
      uint32_t exp = (uint32_t)strtoul(a + 4, nullptr, 16);
      upFile.close();
      upOpen = false;
      if (upGot != upSize) {
        LittleFS.remove(UP_TMP);
        return respErr("FILE_END", "SIZE");
      }
      if ((upCrc ^ 0xFFFFFFFFUL) != exp) {
        LittleFS.remove(UP_TMP);
        return respErr("FILE_END", "CRC");
      }
      char path[40];
      snprintf(path, sizeof(path), "/%s", upName);
      LittleFS.remove(path);
      if (!LittleFS.rename(UP_TMP, path)) {
        LittleFS.remove(UP_TMP);
        return respErr("FILE_END", "FAIL");
      }
      G.notesDirty = true;
      statusDirty = true;
      respOk("FILE_END", upName);
      return;
    }
    if (eqCI(a, "ABORT")) {
      upAbort();
      respOk("FILE_ABORT");
      return;
    }
    return respErr("FILE", "BAD_ARG");
  }
  if (startsCI(s, "ANIM:")) {
    const char* a = s + 5;
    if (startsCI(a, "PLAY")) {
      if (G.streaming) return respErr("ANIM", "BUSY_STREAM");
      long fps = (a[4] == ':') ? strtol(a + 5, nullptr, 10) : 10;
      if (fps < 1 || fps > 25) return respErr("ANIM", "BAD_ARG");
      G.animFps = (uint8_t)fps;
      G.animReq = 1;
      respOk("ANIM", "PLAY");
    } else if (eqCI(a, "STOP")) {
      G.animReq = 2;
      respOk("ANIM", "STOP");
    } else return respErr("ANIM", "BAD_ARG");
    return;
  }
  if (startsCI(s, "SCHED:")) {
    const char* a = s + 6;
    bool isSleep = startsCI(a, "SLEEP:");
    bool isWake = startsCI(a, "WAKE:");
    if (!isSleep && !isWake) return respErr("SCHED", "BAD_ARG");
    const char* v = a + (isSleep ? 6 : 5);
    int16_t m = -1;
    if (!eqCI(v, "OFF")) {
      int hh, mm;
      if (sscanf(v, "%d:%d", &hh, &mm) != 2 || hh < 0 || hh > 23 || mm < 0 || mm > 59) return respErr("SCHED", "BAD_ARG");
      m = (int16_t)(hh * 60 + mm);
    }
    if (isSleep) G.schedSleepMin = m;
    else G.schedWakeMin = m;
    schedSave();
    respOk("SCHED", v);
    return;
  }
  if (eqCI(s, "GET_SCHED")) {
    char b[24], x[8], y[8];
    if (G.schedSleepMin < 0) strcpy(x, "--");
    else snprintf(x, sizeof(x), "%02d:%02d", G.schedSleepMin / 60, G.schedSleepMin % 60);
    if (G.schedWakeMin < 0) strcpy(y, "--");
    else snprintf(y, sizeof(y), "%02d:%02d", G.schedWakeMin / 60, G.schedWakeMin % 60);
    snprintf(b, sizeof(b), "%s|%s", x, y);
    respOk("GET_SCHED", b);
    return;
  }
  if (startsCI(s, "NOTIF:")) {   // NOTIF:<W|T|C|N>:<sender>  five second banner
    char icon = (char)toupper((unsigned char)s[6]);
    if (s[7] != ':' || !strchr("WTCN", icon) || icon == '\0') return respErr("NOTIF", "BAD_ARG");
    if (G.screenOff || G.streaming || G.alarmRinging || G.bleOta || G.animActive) return respOk("NOTIF", "SKIP");
    sanitizeText(G.notifTitle, sizeof(G.notifTitle), s + 8);
    G.notifIcon = icon;
    G.notifUntil = now + 5000UL;
    wakeUp();
    fxNotify(80);
    respOk("NOTIF");
    return;
  }
  respErr("CMD", "UNKNOWN");
}

// ---------- BLE callbacks (run in the NimBLE host task, only queue work) ----------
class AppServerCb : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer* s, ble_gap_conn_desc* d) override {
    bleConnId = d->conn_handle;
    bleMtu = 23;
    authed = false;
    bleConnected = true;
    G.bleLink = true;
    s->updateConnParams(d->conn_handle, 6, 12, 0, 300);   // 7.5-15 ms interval: commands feel instant, OTA and stream stay fast
  }
  void onDisconnect(NimBLEServer* s) override {
    (void)s;
    bleConnected = false;
    G.bleLink = false;
    authed = false;
    evtDisc = true;
  }
  void onMTUChange(uint16_t mtu, ble_gap_conn_desc* d) override {
    (void)d;
    bleMtu = mtu;
  }
};
static AppServerCb appServerCb;

class CmdCb : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c) override {
    NimBLEAttValue v = c->getValue();
    cmdPush(v.data(), v.size());
  }
};
class StrmCb : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c) override {
    if (!G.streaming || !authed) return;
    NimBLEAttValue v = c->getValue();
    const uint8_t* d = v.data();
    size_t n = v.size();
    if (n <= STREAM_HDR) return;
    uint8_t seq = d[0];
    uint16_t off = rd16(d + 1);
    uint8_t flags = d[3];
    size_t pl = n - STREAM_HDR;
    const uint8_t* p = d + STREAM_HDR;
    if (flags & 0x01) {   // RESET: forget sequence state
      asmActive = false;
      asmFill = 0;
      haveLastSeq = false;
    }
    streamLastFrameAt = millis();   // any packet counts as keep-alive
    if (off == 0) {                 // first chunk of a frame
      if (haveLastSeq && (int8_t)(seq - lastSeq) <= 0) {   // stale or duplicate frame
        asmActive = false;
        return;
      }
      asmSeq = seq;
      asmFill = 0;
      asmActive = true;
    }
    if (!asmActive || seq != asmSeq || off != asmFill || (size_t)off + pl > FRAME_BYTES) {
      asmActive = false;
      return;
    }
    memcpy(asmBuf + off, p, pl);
    asmFill += (uint16_t)pl;
    if (asmFill == FRAME_BYTES) {
      portENTER_CRITICAL(&protoMux);
      memcpy(showBuf, asmBuf, FRAME_BYTES);
      frameReady = true;
      streamHasFrame = true;
      portEXIT_CRITICAL(&protoMux);
      lastSeq = asmSeq;
      haveLastSeq = true;
      asmActive = false;
    }
  }
};
class OctlCb : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c) override {
    if (!authed) return;
    NimBLEAttValue v = c->getValue();
    ctlPush(v.data(), v.size());
  }
};
class OdatCb : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c) override {
    if (!authed || otaState != OTA_RX) return;
    NimBLEAttValue v = c->getValue();
    if (!otaPush(v.data(), v.size())) otaOverflow = true;
  }
};
static CmdCb cmdCb;
static StrmCb strmCb;
static OctlCb octlCb;
static OdatCb odatCb;

// ---------- Attach to the BLE server (called from networkBegin) ----------
static void protoAttach(NimBLEServer* srv) {
  bleSrv = srv;
  // Passkey pairing (phone shows a dialog, user types BLE_PASSKEY) + bonding
  NimBLEDevice::setSecurityAuth(true, true, true);
  NimBLEDevice::setSecurityIOCap(BLE_HS_IO_DISPLAY_ONLY);
  NimBLEDevice::setSecurityPasskey(BLE_PASSKEY);
  NimBLEDevice::setMTU(247);
  srv->setCallbacks(&appServerCb, false);

  NimBLEService* svc = srv->createService(APP_SVC_UUID);
  const uint32_t RDS = NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::READ_ENC | NIMBLE_PROPERTY::READ_AUTHEN;
  const uint32_t WRS = NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_ENC | NIMBLE_PROPERTY::WRITE_AUTHEN;
  const uint32_t WNS = NIMBLE_PROPERTY::WRITE_NR | NIMBLE_PROPERTY::WRITE_ENC | NIMBLE_PROPERTY::WRITE_AUTHEN;

  chCmd = svc->createCharacteristic(APP_CMD_UUID, WRS | RDS | NIMBLE_PROPERTY::NOTIFY);
  chCmd->setCallbacks(&cmdCb);
  chStat = svc->createCharacteristic(APP_STAT_UUID, RDS | NIMBLE_PROPERTY::NOTIFY);
  chStor = svc->createCharacteristic(APP_STOR_UUID, RDS);
  chStrm = svc->createCharacteristic(APP_STRM_UUID, WNS);
  chStrm->setCallbacks(&strmCb);
  chOctl = svc->createCharacteristic(APP_OCTL_UUID, WRS | RDS | NIMBLE_PROPERTY::NOTIFY);
  chOctl->setCallbacks(&octlCb);
  chOdat = svc->createCharacteristic(APP_ODAT_UUID, WNS);
  chOdat->setCallbacks(&odatCb);
  chStor->setValue((const uint8_t*)"{}", 2);
  svc->start();
}

static void protoWifiEvent(bool on) {
  if (!bleConnected || !authed) return;
  if (on) sendResp("EVT:WIFI_ON:192.168.4.1");
  else sendResp("EVT:WIFI_OFF:DEVICE");
}

// ---------- Main-loop service ----------
static void protoLoop() {
  uint32_t now = millis();

  if (evtDisc) {
    evtDisc = false;
    if (G.streaming) streamStop("DISCONNECT");
    if (otaActive()) otaAbort(0, false);
    upAbort();
    musicStop();   // nobody is feeding the equalizer any more; the app sends MUS:PLAY again after it reconnects
    telLeaseUntil = 0;
    telPend = 0;
    NimBLEDevice::startAdvertising();   // no-op while already advertising
  }
  if (upOpen && now - upLast > 15000UL) upAbort();   // upload went quiet

  CmdSlot c;
  while (cmdPop(c)) {
    // any real command counts as activity (polling and handshake do not, or the app would keep the pet awake)
    if (strncmp(c.s, "GET_", 4) != 0 && strncmp(c.s, "HELLO", 5) != 0 && strncmp(c.s, "AUTH", 4) != 0 &&
        strncmp(c.s, "TIME", 4) != 0 && strncmp(c.s, "MON:", 4) != 0)
      G.lastActivity = now;
    execCommand(c.s);
  }

  if (G.timerDoneMin) {   // study session finished: tell the phone so it can vibrate and notify
    char b[32];
    snprintf(b, sizeof(b), "EVT:TIMER_DONE:%u", (unsigned)G.timerDoneMin);
    G.timerDoneMin = 0;
    if (authed) sendResp(b);
  }

  telLoop(now);
  if (G.restartAt && (int32_t)(now - G.restartAt) >= 0) ESP.restart();
  streamPump(now);
  otaPump(now);
  cleanPump();

  if (!slotConfirmed && now > SLOT_CONFIRM_MS) {   // the new firmware survived 15 s: cancel rollback
    esp_ota_mark_app_valid_cancel_rollback();
    slotConfirmed = true;
  }

  if (authed && (now - lastStatusAt >= STATUS_PERIOD_MS || (statusDirty && now - lastStatusAt >= 400)) && !otaActive() &&
      !G.streaming) {
    publishStatus();
  }
}
