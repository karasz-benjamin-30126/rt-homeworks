// Tracker personal de autobuz pe ESP32-C3 Super Mini.
//
// Aplicația Java calculează în cât timp ajunge autobuzul în stație și trimite
// periodic (la 5 s) "TRACK;eta;walk;vehicul". Placa:
//   - numără singură timpul între mesaje și arată pe LED cât mai aveți până
//     trebuie să plecați spre stație (slack = eta - walk - timpul scurs);
//   - detectează datele vechi (aplicația sau rețeaua au căzut);
//   - trimite BOARDED la apăsarea butonului BOOT și așteaptă confirmarea.
//
//   ISR buton BOOT --(coada butonului)--> task buton (sporadic) --> events: BOARDED
//                                              |   ^ (repetă dacă nu vine ACK)
//                                              v   |
//   command_received --(coada comenzilor)--> task comenzi (sporadic)
//   (task MQTT)                                    |
//                                                  v
//                                  [ starea trackerului ] <-- mutex
//                                                  |
//                                                  v
//                                  task LED (periodic, 50 ms) --> LED
//
//   task heartbeat (periodic, 30 s) --> events: HELLO
//
// Placa: ESP32C3 Dev Module, USB CDC On Boot: Enabled. Serial Monitor: 115200 baud.

#include "config.h"
#include "connection.h"

// ---------------------------------------------------------------------------
// Starea trackerului, partajată de taskuri, protejată de g_state_mutex.
// ---------------------------------------------------------------------------

// Ce a cerut ultima dată aplicația.
enum Mode { MODE_IDLE, MODE_NOBUS, MODE_TRACK };
const char* const MODE_NAMES[] = {"IDLE", "NOBUS", "TRACK"};

// Tipare temporare, afișate peste mod câteva secunde.
enum Overlay { OV_NONE, OV_CONFIRM, OV_ERROR };

struct TrackerState {
    Mode mode;
    int32_t eta_s;          // ETA autobuzului la primirea ultimei comenzi TRACK
    int32_t walk_s;         // timpul de mers pe jos până la stație
    char vehicle[12];       // numărul de parc al autobuzului urmărit
    uint32_t updated_ms;    // millis() la ultima comandă primită
    bool awaiting_ack;      // s-a trimis BOARDED, se așteaptă ACK/NACK
    Overlay overlay;
    uint32_t overlay_start_ms;
};

static TrackerState g_state;
static SemaphoreHandle_t g_state_mutex;

// Elementele cozilor. Momentul apăsării se ia în ISR, nu când îl preia taskul.
struct ButtonEvent {
    uint32_t ms;
};
struct Command {
    char text[COMMAND_MAX_LEN];
};

static QueueHandle_t g_button_queue;
static QueueHandle_t g_command_queue;

// ---------------------------------------------------------------------------
// Tiparele LED-ului: segmente alternante aprins/stins, în ms, începând cu aprins.
// ---------------------------------------------------------------------------

struct Pattern {
    const char* name;
    uint16_t seg[8];
    uint8_t n;
};

const Pattern P_OFF = {"stins", {0}, 0};
const Pattern P_NODATA = {"fara date/autobuz", {100, 150, 100, 2650}, 4};  // dublu flash la 3 s
const Pattern P_FAR = {"DEPARTE", {100, 1900}, 2};                         // un flash la 2 s
const Pattern P_SOON = {"PREGATESTE-TE", {500, 500}, 2};                   // 1 Hz
const Pattern P_GO = {"PLEACA ACUM", {125, 125}, 2};                       // 4 Hz
const Pattern P_LATE = {"GRABESTE-TE", {1000, 0}, 2};                      // aprins continuu
const Pattern P_WAIT_ACK = {"astept confirmarea", {50, 50}, 2};            // 10 Hz
const Pattern P_CONFIRM = {"URCAT, confirmat", {600, 300, 600, 300, 600, 300}, 6};  // 3 impulsuri lungi
const Pattern P_ERROR = {"eroare", {100, 100, 100, 100, 100, 700, 100, 100}, 8};

static uint32_t pattern_length(const Pattern* p) {
    uint32_t sum = 0;
    for (int i = 0; i < p->n; i++) sum += p->seg[i];
    return sum;
}

// LED-ul este aprins la momentul t (ms de la începutul tiparului)?
static bool pattern_on(const Pattern* p, uint32_t t) {
    uint32_t len = pattern_length(p);
    if (len == 0) return false;
    t %= len;
    for (int i = 0; i < p->n; i++) {
        if (t < p->seg[i]) return (i % 2) == 0;
        t -= p->seg[i];
    }
    return false;
}

// Alege tiparul din starea copiată. Întoarce și momentul de referință al tiparului.
static const Pattern* choose_pattern(const TrackerState& s, uint32_t now, uint32_t* ref) {
    *ref = 0;
    if (s.overlay != OV_NONE) {
        const Pattern* p = (s.overlay == OV_CONFIRM) ? &P_CONFIRM : &P_ERROR;
        *ref = s.overlay_start_ms;
        return p;
    }
    if (s.awaiting_ack) return &P_WAIT_ACK;
    if (s.mode == MODE_IDLE) return &P_OFF;
    if (now - s.updated_ms > STALE_MS) return &P_NODATA;  // aplicația nu mai trimite
    if (s.mode == MODE_NOBUS) return &P_NODATA;
    int32_t slack = s.eta_s - s.walk_s - (int32_t)((now - s.updated_ms) / 1000);
    if (slack > SLACK_FAR_S) return &P_FAR;
    if (slack > SLACK_SOON_S) return &P_SOON;
    if (slack > 0) return &P_GO;
    return &P_LATE;
}

// ---------------------------------------------------------------------------
// Task LED: periodic, T = LED_PERIOD_MS, cea mai mare prioritate (RM).
// ---------------------------------------------------------------------------

static void led_task(void* arg) {
    (void)arg;
    const Pattern* shown = nullptr;
    TickType_t last_wake = xTaskGetTickCount();
    for (;;) {
        uint32_t now = millis();
        TrackerState s;
        xSemaphoreTake(g_state_mutex, portMAX_DELAY);
        // tiparele temporare se termină singure, după o singură parcurgere
        if (g_state.overlay != OV_NONE) {
            const Pattern* p = (g_state.overlay == OV_CONFIRM) ? &P_CONFIRM : &P_ERROR;
            if (now - g_state.overlay_start_ms >= pattern_length(p)) g_state.overlay = OV_NONE;
        }
        s = g_state;
        xSemaphoreGive(g_state_mutex);

        uint32_t ref;
        const Pattern* p = choose_pattern(s, now, &ref);
        digitalWrite(LED_PIN, pattern_on(p, now - ref) ? LOW : HIGH);  // aprins pe LOW
        if (p != shown) {  // Serial doar la schimbare, fără mutex
            shown = p;
            Serial.printf("[led] %s\n", p->name);
        }
        xTaskDelayUntil(&last_wake, pdMS_TO_TICKS(LED_PERIOD_MS));
    }
}

// ---------------------------------------------------------------------------
// Task heartbeat: periodic, T = HEARTBEAT_PERIOD_MS. Aplicația descoperă
// placa din HELLO și o uită dacă tace mai mult de 2 minute.
// ---------------------------------------------------------------------------

static void heartbeat_task(void* arg) {
    (void)arg;
    TickType_t last_wake = xTaskGetTickCount();
    for (;;) {
        char msg[64];
        snprintf(msg, sizeof(msg), "HELLO;%s;%lld", DEVICE_ID, (long long)epoch_ms());
        mqtt_publish("events", msg);
        xTaskDelayUntil(&last_wake, pdMS_TO_TICKS(HEARTBEAT_PERIOD_MS));
    }
}

// ---------------------------------------------------------------------------
// Task comenzi: sporadic, preia comenzile puse în coadă de command_received().
// ---------------------------------------------------------------------------

static void handle_command(char* text) {
    char* save = nullptr;
    char* kind = strtok_r(text, ";", &save);
    if (kind == nullptr) return;
    uint32_t now = millis();

    if (strcmp(kind, "TRACK") == 0) {
        char* eta = strtok_r(nullptr, ";", &save);
        char* walk = strtok_r(nullptr, ";", &save);
        char* vehicle = strtok_r(nullptr, ";", &save);
        if (eta == nullptr || walk == nullptr) {
            Serial.println("[cmd] TRACK incomplet, ignorat");
            return;
        }
        xSemaphoreTake(g_state_mutex, portMAX_DELAY);
        g_state.mode = MODE_TRACK;
        g_state.eta_s = atoi(eta);
        g_state.walk_s = atoi(walk);
        strlcpy(g_state.vehicle, vehicle ? vehicle : "?", sizeof(g_state.vehicle));
        g_state.updated_ms = now;
        xSemaphoreGive(g_state_mutex);
    } else if (strcmp(kind, "NOBUS") == 0) {
        char* walk = strtok_r(nullptr, ";", &save);
        xSemaphoreTake(g_state_mutex, portMAX_DELAY);
        g_state.mode = MODE_NOBUS;
        if (walk) g_state.walk_s = atoi(walk);
        g_state.updated_ms = now;
        xSemaphoreGive(g_state_mutex);
    } else if (strcmp(kind, "IDLE") == 0) {
        xSemaphoreTake(g_state_mutex, portMAX_DELAY);
        g_state.mode = MODE_IDLE;
        g_state.updated_ms = now;
        xSemaphoreGive(g_state_mutex);
    } else if (strcmp(kind, "ACK") == 0 || strcmp(kind, "NACK") == 0) {
        bool ok = kind[0] == 'A';
        char* vehicle = strtok_r(nullptr, ";", &save);
        bool was_waiting;
        xSemaphoreTake(g_state_mutex, portMAX_DELAY);
        was_waiting = g_state.awaiting_ack;
        g_state.awaiting_ack = false;
        if (was_waiting) {
            g_state.overlay = ok ? OV_CONFIRM : OV_ERROR;
            g_state.overlay_start_ms = now;
        }
        if (ok) g_state.mode = MODE_IDLE;  // urmărirea s-a terminat
        xSemaphoreGive(g_state_mutex);
        if (ok) {
            Serial.printf("[cmd] urcare confirmată, vehiculul %s\n", vehicle ? vehicle : "?");
        } else {
            Serial.println("[cmd] urcare respinsă de aplicație (nu urmărea nicio linie)");
        }
    } else {
        Serial.printf("[cmd] comandă necunoscută: %s\n", kind);
    }
}

static void command_task(void* arg) {
    (void)arg;
    Command cmd;
    for (;;) {
        if (xQueueReceive(g_command_queue, &cmd, portMAX_DELAY) == pdTRUE) {
            handle_command(cmd.text);
        }
    }
}

// Apelată pe taskul clientului MQTT: doar copiază comanda în coadă.
void command_received(const char* text) {
    Command cmd;
    strlcpy(cmd.text, text, sizeof(cmd.text));
    if (xQueueSend(g_command_queue, &cmd, 0) != pdTRUE) {
        Serial.println("[mqtt] coada comenzilor e plină, comandă pierdută");
    }
}

// ---------------------------------------------------------------------------
// Butonul BOOT: ISR + task sporadic.
// ---------------------------------------------------------------------------

void IRAM_ATTR button_isr(void) {
    ButtonEvent ev = {millis()};
    BaseType_t woken = pdFALSE;
    xQueueSendFromISR(g_button_queue, &ev, &woken);  // dacă e plină, apăsarea se pierde
    portYIELD_FROM_ISR(woken);
}

static void publish_boarded(int attempt) {
    char msg[64];
    snprintf(msg, sizeof(msg), "BOARDED;%s;%lld", DEVICE_ID, (long long)epoch_ms());
    mqtt_publish("events", msg);
    Serial.printf("[buton] BOARDED trimis (încercarea %d)\n", attempt);
}

static void button_task(void* arg) {
    (void)arg;
    uint32_t last_accepted = 0;
    bool have_last = false;
    int attempts = 0;
    uint32_t deadline = 0;  // millis() până la care așteptăm ACK

    for (;;) {
        bool waiting;
        xSemaphoreTake(g_state_mutex, portMAX_DELAY);
        waiting = g_state.awaiting_ack;
        xSemaphoreGive(g_state_mutex);

        TickType_t timeout = portMAX_DELAY;
        if (waiting) {
            int32_t left = (int32_t)(deadline - millis());
            timeout = pdMS_TO_TICKS(left > 0 ? left : 0);
        }

        ButtonEvent ev;
        if (xQueueReceive(g_button_queue, &ev, timeout) == pdTRUE) {
            // sporadic: apăsările prea dese (inclusiv bounce-ul contactelor) se resping
            if (have_last && ev.ms - last_accepted < MIN_INTERARRIVAL_MS) {
                continue;
            }
            have_last = true;
            last_accepted = ev.ms;

            Mode mode;
            xSemaphoreTake(g_state_mutex, portMAX_DELAY);
            mode = g_state.mode;
            waiting = g_state.awaiting_ack;
            bool start = !waiting && mode != MODE_IDLE;
            if (start) {
                g_state.awaiting_ack = true;
            } else if (!waiting) {
                g_state.overlay = OV_ERROR;  // nimic de confirmat
                g_state.overlay_start_ms = millis();
            }
            xSemaphoreGive(g_state_mutex);

            if (waiting) {
                Serial.println("[buton] apăsare ignorată: aștept deja confirmarea");
            } else if (!start) {
                Serial.println("[buton] apăsare ignorată: nu se urmărește nicio linie");
            } else {
                attempts = 1;
                deadline = millis() + ACK_TIMEOUT_MS;
                publish_boarded(attempts);
            }
        } else if (waiting) {
            // a expirat așteptarea ACK: mai încercăm sau renunțăm
            xSemaphoreTake(g_state_mutex, portMAX_DELAY);
            bool still = g_state.awaiting_ack;
            bool give_up = still && attempts >= BOARDED_MAX_ATTEMPTS;
            if (give_up) {
                g_state.awaiting_ack = false;
                g_state.overlay = OV_ERROR;
                g_state.overlay_start_ms = millis();
            }
            xSemaphoreGive(g_state_mutex);

            if (give_up) {
                Serial.println("[buton] nicio confirmare de la aplicație, renunț");
            } else if (still) {
                attempts++;
                deadline = millis() + ACK_TIMEOUT_MS;
                publish_boarded(attempts);
            }
        }
    }
}

// ---------------------------------------------------------------------------

void setup() {
    Serial.begin(115200);
    Serial.setTxTimeoutMs(0);  // fără Serial Monitor deschis, Serial nu blochează taskurile
    uint32_t t = millis();
    while (!Serial && millis() - t < 3000) delay(10);
    delay(200);
    Serial.println();
    Serial.printf("=== tema 04 tracker: STUDENT %s, DEVICE_ID %s ===\n", STUDENT, DEVICE_ID);

    pinMode(LED_PIN, OUTPUT);
    digitalWrite(LED_PIN, HIGH);  // stins
    pinMode(BUTTON_PIN, INPUT_PULLUP);

    wifi_connect();
    time_sync();

    // starea, mutexul și cozile: înainte de mqtt_start(), care poate livra comenzi imediat
    memset(&g_state, 0, sizeof(g_state));
    g_state.mode = MODE_IDLE;
    g_state.updated_ms = millis();
    g_state_mutex = xSemaphoreCreateMutex();
    g_button_queue = xQueueCreate(8, sizeof(ButtonEvent));
    g_command_queue = xQueueCreate(8, sizeof(Command));

    mqtt_start();

    // Priorități (între 2 și 19): taskurile periodice după Rate Monotonic
    // (LED 50 ms > heartbeat 30 s); sporadicele între ele, butonul peste
    // comenzi (reacția la utilizator contează mai mult). Vezi README.md.
    xTaskCreate(led_task, "led", 4096, nullptr, 5, nullptr);
    xTaskCreate(button_task, "button", 4096, nullptr, 4, nullptr);
    xTaskCreate(command_task, "commands", 4096, nullptr, 3, nullptr);
    xTaskCreate(heartbeat_task, "heartbeat", 4096, nullptr, 2, nullptr);

    attachInterrupt(digitalPinToInterrupt(BUTTON_PIN), button_isr, FALLING);
}

void loop() {
    // totul se face în taskuri
    vTaskDelay(pdMS_TO_TICKS(1000));
}
