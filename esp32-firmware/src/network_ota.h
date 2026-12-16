#pragma once
#include <WiFi.h>
#include <WebServer.h>
#include <Update.h>
#include <LittleFS.h>
#include <ArduinoJson.h>
#include <NimBLEDevice.h>
#include <esp_ota_ops.h>
#include <esp_task_wdt.h>
#include <Adafruit_SSD1306.h>
#include "config.h"
#include "menu.h"

// Implemented in proto.h (included after this header)
static void protoAttach(NimBLEServer* srv);
static void protoLoop();
static void protoWifiEvent(bool on);
static inline bool battOkWifi() { return G.batteryPct < 0 || G.batteryPct >= BAT_MIN_WIFI_PCT; }

static WebServer server(80);
static bool wifiOtaUploading = false;
static TagScan httpTag;
static Adafruit_SSD1306* otaDisplay = nullptr;
static uint32_t wifiLastActivity = 0;
static bool otaRejected = false;
static bool otaFinished = false;
static int otaHttpCode = 400;
static const char* otaError = "no file";
static uint32_t rebootAt = 0;
static int otaLastPct = -1;

// ---------- Helpers ----------
static inline void sendError(int code, const char* msg) {
  JsonDocument doc;
  doc["ok"] = false;
  doc["error"] = msg;
  String out;
  serializeJson(doc, out);
  server.send(code, "application/json", out);
}

static inline size_t dirBytes(const char* path) {
  size_t total = 0;
  File dir = LittleFS.open(path);
  if (!dir || !dir.isDirectory()) return 0;
  File f = dir.openNextFile();
  while (f) {
    if (f.isDirectory()) total += dirBytes(f.path());
    else total += f.size();
    f = dir.openNextFile();
  }
  return total;
}

// Everything in LittleFS is treated as cache/temporary data
static inline void wipeDir(const char* path) {
  while (true) {
    File dir = LittleFS.open(path);
    if (!dir || !dir.isDirectory()) return;
    File f = dir.openNextFile();
    if (!f) return;
    String p = f.path();
    bool isDir = f.isDirectory();
    f.close();
    dir.close();
    if (isDir) wipeDir(p.c_str());
    bool ok = isDir ? LittleFS.rmdir(p) : LittleFS.remove(p);
    if (!ok) return;
    esp_task_wdt_reset();
  }
}

static inline const char* moodName() {
  if (G.timerRunning) return "STUDY";
  return MOOD_NAMES[G.mood < MOOD_COUNT ? G.mood : MOOD_IDLE];
}

static inline uint32_t flashUsedKb() {
  return (ESP.getSketchSize() + LittleFS.usedBytes()) / 1024;
}

// ---------- REST handlers ----------
static inline void handleStatus() {
  wifiLastActivity = millis();
  JsonDocument doc;
  doc["battery_pct"] = G.batteryPct;
  doc["voltage"] = serialized(String(G.voltage, 2));
  doc["charging"] = false;   // no charge-detect line on this hardware
  doc["mood"] = moodName();
  doc["mute"] = G.mute;
  doc["key_lock"] = G.keyLock;
  doc["timer_sec"] = (G.timerLeftMs + 999) / 1000;
  doc["timer_running"] = G.timerRunning;
  doc["flash_total_kb"] = ESP.getFlashChipSize() / 1024;
  doc["flash_used_kb"] = flashUsedKb();
  doc["cache_kb"] = dirBytes("/") / 1024;
  String out;
  serializeJson(doc, out);
  server.send(200, "application/json", out);
}

static inline bool parseBool(const String& v, bool current) {
  if (v.equalsIgnoreCase("true") || v == "1" || v.equalsIgnoreCase("on")) return true;
  if (v.equalsIgnoreCase("false") || v == "0" || v.equalsIgnoreCase("off")) return false;
  return !current;   // empty or unknown value toggles
}

static inline bool applyMoodId(Mood m) {
  wakeUp();
  setMood(m, 5000);
  if (m == MOOD_SLEEP) G.lastActivity = millis() - SLEEP_AFTER_MS;
  screen = SCR_HOME;
  return true;
}

static inline bool applyMood(const String& v) {
  if (v.equalsIgnoreCase("NEUTRAL")) return applyMoodId(MOOD_IDLE);   // alias used by older apps
  for (uint8_t i = 0; i < MOOD_COUNT; i++) {
    if (v.equalsIgnoreCase(MOOD_NAMES[i])) return applyMoodId((Mood)i);
  }
  return false;
}

static inline void handleControl() {
  wifiLastActivity = millis();
  JsonDocument doc;
  if (deserializeJson(doc, server.arg("plain"))) return sendError(400, "bad json");
  String action = doc["action"] | "";
  String value = doc["value"].isNull() ? String() : doc["value"].as<String>();
  long num = value.toInt();
  if ((action == "TIMER_START" || action == "ALARM") && (num < 0 || num > 1440))
    return sendError(400, "minutes out of range");

  if (action == "TIMER_START") {          // value: minutes (empty = resume)
    timerStart((uint32_t)num);
    screen = SCR_HOME;
  } else if (action == "TIMER_PAUSE") {
    timerPause();
  } else if (action == "TIMER_RESET") {
    timerReset();
  } else if (action == "MOOD") {
    if (!applyMood(value)) return sendError(400, "unknown mood");
  } else if (action == "MUTE") {
    G.mute = parseBool(value, G.mute);
  } else if (action == "KEY_LOCK") {
    G.keyLock = parseBool(value, G.keyLock);
  } else if (action == "TEXT") {
    wakeUp();
    screen = SCR_HOME;
    showPopup(value.c_str(), 5000);
  } else if (action == "ALARM") {         // value: minutes from now (0 = cancel)
    alarmSetMinutes((uint32_t)num);
    showPopup(num > 0 ? "ALARM SET" : "ALARM OFF");
  } else {
    return sendError(400, "unknown action");
  }
  server.send(200, "application/json", "{\"ok\":true}");
}

static inline void handleWifi() {
  wifiLastActivity = millis();
  JsonDocument doc;
  if (deserializeJson(doc, server.arg("plain")) || !doc["enabled"].is<bool>())
    return sendError(400, "bad json");
  bool enabled = doc["enabled"];
  server.send(200, "application/json", "{\"ok\":true}");
  if (!enabled) {
    delay(200);   // let the response leave before the radio drops
    G.wifiReq = WIFI_REQ_OFF;
  }
}

static inline void handleClean() {
  wifiLastActivity = millis();
  if (G.bleOta || G.streaming) return sendError(409, "busy");
  wipeDir("/");
  esp_ota_mark_app_valid_cancel_rollback();
  JsonDocument doc;
  doc["ok"] = true;
  doc["flash_total_kb"] = ESP.getFlashChipSize() / 1024;
  doc["flash_used_kb"] = flashUsedKb();
  doc["cache_kb"] = dirBytes("/") / 1024;
  doc["ota_free_kb"] = ESP.getFreeSketchSpace() / 1024;
  String out;
  serializeJson(doc, out);
  server.send(200, "application/json", out);
}

// ---------- OTA ----------
static inline void drawOtaProgress(int pct) {
  if (!otaDisplay || pct == otaLastPct) return;
  otaLastPct = pct;
  Adafruit_SSD1306& d = *otaDisplay;
  d.clearDisplay();
  d.setTextColor(SSD1306_WHITE);
  centerText(d, "UPDATING...", 8, 1);
  d.drawRect(4, 24, 120, 14, SSD1306_WHITE);
  d.fillRect(6, 26, 116 * pct / 100, 10, SSD1306_WHITE);
  char buf[8];
  snprintf(buf, sizeof(buf), "%d%%", pct);
  centerText(d, buf, 44, 2);
  d.display();
}

static inline void rejectOta(int code, const char* why) {
  otaRejected = true;
  otaHttpCode = code;
  otaError = why;
  if (Update.isRunning()) Update.abort();
}

static inline void handleUpdateUpload() {
  // WebServer also calls this for non-multipart bodies, where upload() is invalid
  if (!server.header("Content-Type").startsWith("multipart/")) return;
  HTTPUpload& up = server.upload();
  esp_task_wdt_reset();
  wifiLastActivity = millis();

  if (up.status == UPLOAD_FILE_START) {
    otaRejected = false;
    otaFinished = false;
    otaLastPct = -1;
    httpTag = TagScan();
    if (server.header("X-OTA-Key") != OTA_KEY) rejectOta(401, "bad OTA key");
    else if (G.batteryPct >= 0 && G.batteryPct < BAT_MIN_OTA_PCT) rejectOta(403, "battery below 20%");
    else if (G.bleOta || G.streaming) rejectOta(409, "busy (BLE update or stream running)");
    else wifiOtaUploading = true;
  } else if (up.status == UPLOAD_FILE_WRITE) {
    if (otaRejected) return;
    if (up.totalSize == 0) {   // first chunk
      if (up.currentSize < 34 || up.buf[0] != 0xE9) return rejectOta(400, "not an ESP32 image");
      if (up.buf[12] != 0x05 || up.buf[13] != 0x00) return rejectOta(400, "not an ESP32-C3 image");
      if (!Update.begin(UPDATE_SIZE_UNKNOWN, U_FLASH)) return rejectOta(500, "no OTA space");
      drawOtaProgress(0);
    }
    tagFeed(httpTag, up.buf, up.currentSize);
    if (Update.write(up.buf, up.currentSize) != up.currentSize) return rejectOta(500, "flash write failed");
    long expected = server.header("Content-Length").toInt();
    if (expected > 0) {
      long pct = (long)((uint64_t)(up.totalSize + up.currentSize) * 100 / expected);
      drawOtaProgress((int)(pct > 99 ? 99 : pct));
    }
  } else if (up.status == UPLOAD_FILE_END) {
    if (otaRejected) {
      wifiOtaUploading = false;
      return;
    }
    if (!httpTag.found) {
      rejectOta(400, "not ECHO OS firmware");
    } else if (Update.isRunning() && Update.end(true)) {
      otaFinished = true;
      drawOtaProgress(100);
    } else {
      rejectOta(500, "image verify failed");
    }
    wifiOtaUploading = false;
  } else if (up.status == UPLOAD_FILE_ABORTED) {
    rejectOta(400, "upload aborted");
    wifiOtaUploading = false;
  }
}

static inline void handleUpdateDone() {
  if (server.header("X-OTA-Key") != OTA_KEY) {
    sendError(401, "bad OTA key");
  } else if (otaFinished) {
    server.send(200, "application/json", "{\"ok\":true,\"rebooting\":true}");
    rebootAt = millis() + 1200;
  } else {
    sendError(otaHttpCode, otaError);
    showPopup("UPDATE FAILED", 3000);
  }
  otaFinished = false;
  otaHttpCode = 400;
  otaError = "no file";
}

// ---------- Wi-Fi ----------
static inline void wifiStart() {
  if (!G.wifiOn) {
    IPAddress ip(192, 168, 4, 1), mask(255, 255, 255, 0);
    WiFi.mode(WIFI_AP);
    WiFi.softAPConfig(ip, ip, mask);
    if (!WiFi.softAP(AP_SSID, AP_PASS)) {
      WiFi.mode(WIFI_OFF);
      showPopup("WIFI FAILED");
      return;
    }
    // Many Super Mini boards are unstable at full TX power
    WiFi.setTxPower(WIFI_POWER_8_5dBm);
    server.begin();
    G.wifiOn = true;
    showPopup("WIFI ON");
    protoWifiEvent(true);
  }
  wifiLastActivity = millis();
}

static inline void wifiStop() {
  if (!G.wifiOn) return;
  server.stop();
  WiFi.softAPdisconnect(true);
  WiFi.mode(WIFI_OFF);
  G.wifiOn = false;
  wifiOtaUploading = false;
  showPopup("WIFI OFF");
  protoWifiEvent(false);
}

// ---------- BLE ----------
class WakeCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* c) override {   // runs in the BLE task
    std::string v = c->getValue();
    while (!v.empty() && (v.back() == '\n' || v.back() == '\r' || v.back() == '\0')) v.pop_back();
    if (v == "PIN:" ECHO_PIN_CODE "|CMD:WIFI_ON") G.wifiReq = WIFI_REQ_ON;
    else if (v == "PIN:" ECHO_PIN_CODE "|CMD:WIFI_OFF") G.wifiReq = WIFI_REQ_OFF;
  }
};
static WakeCallbacks wakeCallbacks;

static inline void networkBegin(Adafruit_SSD1306* d) {
  otaDisplay = d;
  WiFi.persistent(false);
  WiFi.mode(WIFI_OFF);

  NimBLEDevice::init(BLE_NAME);
  NimBLEServer* bleServer = NimBLEDevice::createServer();
  protoAttach(bleServer);   // app service: commands, stream, storage, BLE OTA
  NimBLEService* svc = bleServer->createService(BLE_SERVICE_UUID);
  NimBLECharacteristic* ch = svc->createCharacteristic(
      BLE_CHAR_UUID, NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR);
  ch->setCallbacks(&wakeCallbacks);
  ch->setValue("ECHO");
  svc->start();
  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  // Only the app service fits next to the flags; the name goes into the scan response.
  adv->addServiceUUID(APP_SVC_UUID);
  adv->setScanResponse(true);
  adv->setMinInterval(800);    // 500 ms
  adv->setMaxInterval(1600);   // 1000 ms
  adv->start();

  static const char* headers[] = {"X-OTA-Key", "Content-Length", "Content-Type"};
  server.collectHeaders(headers, 3);
  server.on("/status", HTTP_GET, handleStatus);
  server.on("/control", HTTP_POST, handleControl);
  server.on("/wifi", HTTP_POST, handleWifi);
  server.on("/clean", HTTP_POST, handleClean);
  server.on("/update", HTTP_POST, handleUpdateDone, handleUpdateUpload);
  server.onNotFound([]() { sendError(404, "not found"); });
}

static inline void networkLoop() {
  WifiRequest req = G.wifiReq;
  if (req != WIFI_REQ_NONE) {
    G.wifiReq = WIFI_REQ_NONE;
    wakeUp();
    if (G.streaming || G.bleOta || wifiOtaUploading) showPopup("BUSY");
    else if (req == WIFI_REQ_ON) {
      if (battOkWifi()) wifiStart();
      else showPopup("BATTERY LOW");
    } else {
      wifiStop();
    }
  }
  if (G.wifiOn) {
    server.handleClient();
    if (!wifiOtaUploading && !G.streaming && millis() - wifiLastActivity >= WIFI_IDLE_OFF_MS) wifiStop();
  }
  protoLoop();
  if (rebootAt && (int32_t)(millis() - rebootAt) >= 0) ESP.restart();
}
