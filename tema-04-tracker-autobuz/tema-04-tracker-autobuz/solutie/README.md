# Tema 04: Tracker personal de autobuz pe ESP32-C3

Utilizatorul alege în aplicația Java linia, sensul și stația, plus cât îi ia să
meargă pe jos până la stație. LED-ul plăcii îi arată cât mai are până trebuie
să plece de acasă. Când urcă în autobuz apasă **BOOT**, iar aplicația confirmă
urcarea și oprește urmărirea.

## Ce vede utilizatorul

Placa nu afișează distanța până la autobuz, ci **cât timp mai are utilizatorul
până trebuie să plece**:

```
slack = ETA autobuz în stație - timpul de mers pe jos până la stație
```

Asta e întrebarea practică („când ies din casă?”). Autobuzul urmărit este
**primul pe care utilizatorul îl mai poate prinde**: un autobuz care ajunge în
stație înainte ca el să poată ajunge acolo (cu o toleranță de 30 s) este sărit.

### LED-ul (albastru, GPIO 8)

| Situație | Tipar | Sens |
|---|---|---|
| nicio linie urmărită | stins | aplicația nu urmărește nimic |
| fără autobuz de prins / fără date de 60 s | dublu flash la 3 s | se așteaptă date sau autobuze |
| slack > 5 min | un flash scurt la 2 s | **DEPARTE**: mai ai timp |
| 2 min < slack ≤ 5 min | clipire 1 Hz | **PREGĂTEȘTE-TE** |
| 0 < slack ≤ 2 min | clipire rapidă 4 Hz | **PLEACĂ ACUM** |
| slack ≤ 0 | aprins continuu | **GRĂBEȘTE-TE**: doar dacă alergi îl prinzi |
| după BOOT, până la răspuns | pâlpâire 10 Hz | se așteaptă confirmarea aplicației |
| urcare confirmată | 3 impulsuri lungi, apoi stins | urmărirea s-a terminat |
| eroare | 3 flash-uri scurte, de două ori | BOOT fără linie urmărită, respins sau neconfirmat |

Cu cât autobuzul e mai aproape, cu atât LED-ul clipește mai des. Tiparele se
deosebesc ușor cu ochiul.

### Butonul BOOT (GPIO 9)

O apăsare înseamnă **„am urcat”**. Placa trimite `BOARDED`. Aplicația răspunde
`ACK` (urcare înregistrată, urmărire oprită) sau `NACK` (nu urmărea nicio
linie). Fără răspuns în 4 s, placa retrimite, de cel mult 3 ori, apoi arată
eroare. Apăsările la mai puțin de 1 s după una acceptată sunt ignorate, ceea ce
filtrează și bounce-ul contactelor.

## Arhitectură

```mermaid
flowchart LR
    CTP[CTP Cluj live<br/>serverul cursului]
    subgraph RMQ[RabbitMQ control.aut.utcluj.ro:11156]
        EX{{exchange fanout<br/>cluj.vehicles}}
        Q[(coadă temporară<br/>proprie, exclusivă)]
    end
    REST[API REST<br/>/api/lines, /api/line]
    subgraph JAVA[aplicatie-java]
        CON[TrackerGui / consola<br/>alegere linie/stație, hartă]
        FEED[VehicleFeed]
        ENG[TrackerEngine<br/>proiecție pe traseu, ETA]
        TICK[tick la 5 s]
        LINK[DeviceLink]
    end
    MQTT[(broker MQTT<br/>control.aut.utcluj.ro:11188)]
    ESP[ESP32-C3<br/>esp32_tracker]

    CTP --> EX --> Q --> FEED --> ENG
    REST -- o dată, la alegere --> CON --> ENG
    TICK --> ENG
    TICK -- TRACK / NOBUS / IDLE --> LINK
    LINK -- .../commands --> MQTT --> ESP
    ESP -- .../events HELLO, BOARDED --> MQTT --> LINK
```

### Cine calculează ce

| Aplicația Java | Placa |
|---|---|
| liniile, traseul și stațiile (REST, citite o dată) | numără timpul scurs de la ultima comandă |
| ultima poziție a fiecărui vehicul de pe linie (RabbitMQ) | calculează slack-ul curent și alege tiparul LED |
| proiecția pe traseu, viteza observată, ETA | detectează datele vechi (60 s fără comenzi) |
| autobuzul de prins, starea trimisă la 5 s | butonul (ISR), BOARDED cu retransmisie |
| înregistrarea urcării, ACK/NACK | descoperirea de către aplicație (HELLO) |

Aplicația are datele (traseul are sute de puncte) și le prelucrează. Placa
primește un mesaj scurt și se ocupă de partea de timp real: clipirea precisă,
numărătoarea între actualizări și reacția la buton. Dacă aplicația sau rețeaua
cad, placa observă singură lipsa datelor.

### Estimarea sosirii

Sursa nu are orare și nici estimări, deci ETA se calculează în
`TrackerEngine`:

1. Traseul sensului (`shape`) devine o linie poligonală în metri. Pozițiile
   vehiculelor și ale stației se **proiectează** pe ea și dau metrii parcurși de
   la capăt (`along`). La trasee care trec de două ori prin același loc, se
   alege segmentul cel mai apropiat de poziția anterioară a vehiculului.
2. Distanța rămasă este `along(stație) - along(vehicul)`. Poziția se extrapolează
   de la momentul raportării până acum, cel mult 2 minute (vehiculul poate sta la
   semafor).
3. Viteza este media exponențială (α = 0,3) a vitezei observate între raportări
   succesive. Include opririle și e limitată la 2,5–12 m/s; până la a doua
   raportare se presupun 4,5 m/s (~16 km/h). Câmpul `speed` din mesaje nu se
   folosește: e instantaneu și are unitatea nedocumentată.
4. `ETA = distanța rămasă / viteză`.

### Imperfecțiunile datelor

| Problemă | Tratare |
|---|---|
| `trip_id` lipsă | vehiculul e acceptat doar dacă e la cel mult 60 m de traseu și îl vedem înaintând pe el |
| `trip_id` al celuilalt sens | ignorat (și uitat, dacă trece capătul și se întoarce) |
| poziții vechi sau repetate | ignorate dacă nu sunt mai noi decât ultima; vehiculul e uitat după 3 min fără poziții |
| vehicul care dispare | uitat după 3 min |
| câmpuri lipsă / JSON stricat | mesajul e ignorat, consumatorul continuă |
| `timestamp` lipsă | estimat din `fetched_at - age` |
| linie duplicată (două „12”) | utilizatorul alege varianta; legăturile se fac prin `route_id` |
| API 502/503 | reîncercare de 3 ori la 3 s |

Coada RabbitMQ este **proprie**: temporară, exclusivă și legată de exchange-ul
fanout `cluj.vehicles`. Așa primim toată flota indiferent de colegi. Nu se
folosește coada comună `ctp.cluj.vehicles`.

## Mesaje MQTT

Topic-uri, cu `STUDENT` identic în aplicație și pe placă, iar `ID` =
`esp32-` + ultimii 3 octeți ai adresei MAC:

| Topic | Direcție | QoS |
|---|---|---|
| `ssatr/STUDENT/devices/ID/events` | placă → aplicație | 1 |
| `ssatr/STUDENT/devices/ID/commands` | aplicație → placă | 1 |

Text, câmpuri separate cu `;` (ca în temele 02 și 03):

| Mesaj | Topic | Când | Exemplu |
|---|---|---|---|
| `HELLO;id;ts` | events | la pornire și la 30 s | `HELLO;esp32-a1b2c3;1764489600000` |
| `BOARDED;id;ts` | events | BOOT apăsat (retrimis la 4 s, de cel mult 3 ori) | `BOARDED;esp32-a1b2c3;1764489612345` |
| `TRACK;eta;walk;vehicul` | commands | la 5 s, există autobuz de prins | `TRACK;540;300;848` |
| `NOBUS;walk` | commands | la 5 s, linie urmărită, niciun autobuz de prins | `NOBUS;300` |
| `IDLE` | commands | la 5 s, nicio linie urmărită | `IDLE` |
| `ACK;vehicul` | commands | răspuns la BOARDED, urcare înregistrată | `ACK;848` |
| `NACK` | commands | răspuns la BOARDED, nimic urmărit | `NACK` |

`ts` este timpul Unix în ms (SNTP pe placă), folosit de aplicație pentru a
afișa latența apăsării. `eta` și `walk` sunt în secunde: `eta` este valabil în
momentul trimiterii, iar placa scade singură timpul scurs. Aplicația descoperă
plăcile din `HELLO`/`BOARDED` (abonare cu `+` în locul ID-ului) și uită o placă
după 2 minute fără mesaje.

### Secvența urcării

```mermaid
sequenceDiagram
    participant U as Utilizator
    participant E as ESP32 (ISR + task buton)
    participant M as broker MQTT
    participant J as aplicația Java
    J->>M: TRACK;95;60;848 (la 5 s)
    M->>E: TRACK;95;60;848
    Note over E: slack = 35 s → PLEACĂ ACUM (4 Hz)
    U->>E: apasă BOOT
    Note over E: ISR → coada butonului → task buton<br/>LED 10 Hz (aștept confirmarea)
    E->>M: BOARDED;esp32-a1b2c3;ts
    M->>J: BOARDED;esp32-a1b2c3;ts
    Note over J: urcare înregistrată, urmărire oprită
    J->>M: ACK;848, apoi IDLE
    M->>E: ACK;848
    Note over E: 3 impulsuri lungi, apoi stins
```

## Taskurile plăcii (FreeRTOS)

```mermaid
flowchart TB
    ISR[ISR buton BOOT<br/>FALLING, IRAM] -- ButtonEvent ms --> BQ[(coada butonului, 8)]
    CB[command_received<br/>task-ul clientului MQTT] -- Command text --> CQ[(coada comenzilor, 8)]
    BQ --> BT[task buton<br/>sporadic, prio 4]
    CQ --> CT[task comenzi<br/>sporadic, prio 3]
    BT <--> S[[starea trackerului<br/>mutex]]
    CT --> S
    S --> LT[task LED<br/>periodic 50 ms, prio 5]
    LT --> LED((LED))
    BT -- BOARDED --> MQ[mqtt_publish events]
    HT[task heartbeat<br/>periodic 30 s, prio 2] -- HELLO --> MQ
```

| Task | Tip | Perioadă / declanșare | Prioritate | Ce face |
|---|---|---|---|---|
| `led` | periodic | T = 50 ms, `xTaskDelayUntil` | 5 | copiază starea, calculează slack-ul curent, alege tiparul, comandă LED-ul |
| `button` | sporadic | apăsare din coadă (ISR), interval minim 1 s; timeout pentru retransmisie | 4 | BOARDED, așteaptă ACK cu retransmisie, eroare la epuizarea încercărilor |
| `commands` | sporadic | comandă din coadă | 3 | interpretează TRACK/NOBUS/IDLE/ACK/NACK, actualizează starea |
| `heartbeat` | periodic | T = 30 s, `xTaskDelayUntil` | 2 | publică HELLO |
| ISR buton | întrerupere | front descendent pe GPIO 9 | — | doar `xQueueSendFromISR` cu momentul apăsării |

De ce așa:

- **Prioritățile periodicelor** urmează Rate Monotonic: `led` (50 ms) peste
  `heartbeat` (30 s). `led` are cea mai mare prioritate pentru că jitter-ul lui
  se vede direct (clipire neregulată), iar jobul lui e foarte scurt (o copiere
  sub mutex și un `digitalWrite`).
- **Sporadicele** sunt sub `led` și peste `heartbeat`. Butonul e peste comenzi:
  reacția la utilizator contează mai mult decât o actualizare care oricum se
  repetă la 5 s.
- **Perioada LED-ului** de 50 ms este rezoluția tiparelor: cel mai scurt
  segment are 50 ms (pâlpâirea la 10 Hz).
- **ISR-ul e minim**: fără Serial, mutex sau MQTT; doar pune momentul apăsării
  (`millis()`) în coadă. Momentul se ia în ISR, ca filtrul de 1 s să măsoare
  sosirile reale, nu momentul preluării de către task.
- **`command_received` nu prelucrează nimic**: rulează pe taskul clientului
  MQTT, deci doar copiază textul în coadă (timeout 0).
- **Mutexul** se ține doar pentru citirea/scrierea câmpurilor. Serial și
  `mqtt_publish` se apelează după eliberarea lui.
- **Retransmisia BOARDED** folosește timeout-ul lui `xQueueReceive` din taskul
  butonului, fără un timer separat: taskul așteaptă fie o nouă apăsare, fie
  expirarea termenului pentru ACK.
- **Countdown local**: între două comenzi TRACK (5 s) placa scade singură timpul
  scurs, așa că tiparul trece la momentul potrivit chiar dacă un mesaj întârzie.

## Rulare

### 1. Aplicația Java (Java 17+, Maven)

```
cd aplicatie-java
copy config.example.properties config.properties
```

Completați `config.properties`: `student`, `api.key`, `rabbit.user`,
`rabbit.pass` (primite la laborator). Fișierul e ignorat de git; alternativ,
folosiți variabile de mediu (`TRACKER_API_KEY`, `TRACKER_RABBIT_USER`,
`TRACKER_RABBIT_PASS`, `TRACKER_STUDENT`).

```
mvn -q compile exec:java
```

Se deschide **interfața grafică** (`TrackerGui`), în stilul dashboard-ului de
la tema 03:

- **stânga:** alegerea liniei, a sensului și a stației din liste, apoi timpul de
  mers pe jos și butoanele *Urmărește*, *Oprește* și *Am urcat (fără placă)*.
  Dedesubt sunt **LED-ul plăcii, simulat** cu aceleași reguli ca în
  `esp32_tracker.ino` (tipar, culoare, „pleci în m:ss”) și plăcile conectate;
- **centru:** harta liniei, desenată din `shape`, fără hărți externe. Apar
  traseul, stațiile, stația ta (roșu), autobuzul de prins (portocaliu),
  autobuzele care se apropie (albastru) și restul vehiculelor de pe linie (gri),
  actualizate la fiecare secundă;
- **jos:** tabelul autobuzelor care se apropie (ETA, distanță, vechimea
  poziției) și jurnalul (plăci noi, BOARDED/ACK, erori).

Interfața și consola folosesc aceeași logică (`TrackerService`). Varianta de
consolă:

```
mvn -q compile exec:java -Dexec.mainClass=ssatr.tracker.TrackerApp
```

Pe Windows, ca diacriticele să apară corect în consolă, rulați înainte
`chcp 65001`. Consola cere linia (de exemplu `24B`), sensul, stația (din liste
numerotate) și minutele de mers pe jos. Fără întrebări:

```
mvn -q compile exec:java -Dexec.mainClass=ssatr.tracker.TrackerApp -Dexec.args="--line 24B --dir 0 --stop 5 --walk 4"
```

(`--dir` este indexul sensului, 0 sau 1; `--stop` numără de la 1; pentru liniile
cu nume duplicat folosiți `--route N`.)

Comenzi în consolă: `s` = vehiculele care se apropie și ETA-urile, `n` = altă
linie/stație, `w 3` = alt timp de mers pe jos, `b` = urcare simulată (fără
placă), `q` = ieșire. După pornire, imaginea flotei se adună în aproximativ un
minut: fiecare vehicul apare la următoarea lui poziție nouă.

Testele (proiecția pe traseu, ETA, filtrarea, citirea mesajelor cu câmpuri
lipsă) rulează fără conexiuni: `mvn test`.

### 2. Placa (Arduino IDE)

1. Copiați `esp32_tracker/secrets.example.h` în `esp32_tracker/secrets.h` și
   completați rețeaua Wi-Fi (2.4 GHz). Fișierul e ignorat de git.
2. În `config.h` puneți același `STUDENT` ca în `config.properties`.
3. Placa: **ESP32C3 Dev Module**, *USB CDC On Boot: Enabled*. Încărcați schița.
4. În Serial Monitor (115200) apar `DEVICE_ID`, conectarea și tiparele LED.
   Aplicația afișează „placă nouă: esp32-...” la primul HELLO (cel mult 30 s).

Nu este nevoie de nicio bibliotecă în plus: clientul MQTT este cel din ESP-IDF,
inclus în core-ul Arduino ESP32. `connection.h`/`connection.cpp` sunt preluate
din tema 03.

### Structura

```
solutie/
├── README.md
├── .gitignore                  # config.properties, secrets.h
├── aplicatie-java/
│   ├── pom.xml
│   ├── config.example.properties
│   └── src/
│       ├── main/java/ssatr/tracker/
│       │   ├── TrackerGui.java     # interfața grafică (main implicit)
│       │   ├── MapPanel.java       # harta: traseu, stații, vehicule
│       │   ├── LedPanel.java       # LED-ul plăcii, simulat cu aceleași reguli
│       │   ├── TrackerService.java # logica comună: REST, RabbitMQ, MQTT, tick la 5 s, BOARDED -> ACK
│       │   ├── TrackerApp.java     # varianta de consolă
│       │   ├── Console.java        # alegerea liniei/sensului/stației în consolă
│       │   ├── Config.java         # setări + topic-uri
│       │   ├── TransitApi.java     # REST: /api/lines, /api/line
│       │   ├── Transit.java        # records + citirea JSON
│       │   ├── VehicleFeed.java    # RabbitMQ: coadă proprie pe cluj.vehicles
│       │   ├── Polyline.java       # proiecția pe traseu
│       │   ├── TrackerEngine.java  # urmărire vehicule, viteză, ETA, autobuzul de prins
│       │   └── DeviceLink.java     # MQTT: events / commands
│       └── test/java/ssatr/tracker/TrackerEngineTest.java
└── esp32_tracker/
    ├── esp32_tracker.ino       # taskuri, ISR, tipare LED
    ├── config.h                # STUDENT, pini, perioade, praguri
    ├── secrets.example.h       # model pentru secrets.h (Wi-Fi)
    ├── connection.h            # din tema 03
    └── connection.cpp          # din tema 03
```
