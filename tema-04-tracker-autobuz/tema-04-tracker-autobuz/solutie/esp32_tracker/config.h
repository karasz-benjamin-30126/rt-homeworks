// Setările trackerului și numele topic-urilor MQTT.
//
// Wi-Fi-ul este în secrets.h (ignorat de git): copiați secrets.example.h în
// secrets.h și completați rețeaua. STUDENT trebuie să fie identic cu
// "student" din config.properties al aplicației Java.

#pragma once

#include <Arduino.h>

#include "secrets.h"  // WIFI_SSID, WIFI_PASSWORD

const char* const BROKER_URI = "mqtt://control.aut.utcluj.ro:11188";
const char* const NTP_SERVER = "pool.ntp.org";

const char* const STUDENT = "karasz-benjamin";

// "esp32-" + ultimii 3 octeți ai adresei MAC (citit în connection.cpp)
extern const char* const DEVICE_ID;

// Pinii plăcii ESP32-C3 Super Mini
const int BUTTON_PIN = 9;  // butonul BOOT: LOW cât timp este apăsat (INPUT_PULLUP)
const int LED_PIN = 8;     // LED-ul albastru de pe placă: aprins pe LOW

// Taskuri periodice
const uint32_t LED_PERIOD_MS = 50;           // taskul LED: rezoluția tiparelor de clipire
const uint32_t HEARTBEAT_PERIOD_MS = 30000;  // taskul heartbeat: HELLO către aplicație

// Taskuri sporadice
const uint32_t MIN_INTERARRIVAL_MS = 1000;  // între două apăsări acceptate (și debounce)
const uint32_t ACK_TIMEOUT_MS = 4000;       // cât așteaptă confirmarea unui BOARDED
const int BOARDED_MAX_ATTEMPTS = 3;         // trimiteri BOARDED înainte de eroare

// Fără nicio comandă de la aplicație atâta timp, datele sunt considerate vechi
const uint32_t STALE_MS = 60000;

// Pragurile LED-ului, după timpul rămas până trebuie să plecați spre stație
// (slack = ETA autobuz - timpul de mers pe jos), în secunde
const int32_t SLACK_FAR_S = 300;   // > 5 min: DEPARTE
const int32_t SLACK_SOON_S = 120;  // 2..5 min: PREGĂTEȘTE-TE; 0..2 min: PLEACĂ ACUM; <= 0: GRĂBEȘTE-TE

// Scrie în buf topic-ul "ssatr/<STUDENT>/devices/<DEVICE_ID>/<kind>":
//   "events"    placă -> aplicație: "HELLO;id;ts", "BOARDED;id;ts"
//   "commands"  aplicație -> placă: "TRACK;eta;walk;vehicul", "NOBUS;walk", "IDLE", "ACK;vehicul", "NACK"
inline void make_topic(char* buf, size_t size, const char* kind) {
    snprintf(buf, size, "ssatr/%s/devices/%s/%s", STUDENT, DEVICE_ID, kind);
}
