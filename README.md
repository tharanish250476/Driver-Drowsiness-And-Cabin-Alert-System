# Driver Drowsiness Monitoring System

An ESP32-S3 watches the driver's eye with an IR sensor, shows the status on an LCD and sounds a buzzer when the eyes stay closed too long. A **Java backend** reads the ESP32 over USB and serves a **live web dashboard** that shows the date and time, how many times the eyes closed and opened, and whether the driver is normal or drowsy.

Plug in the ESP32, start the Java program, open `http://localhost:8080` - the readings appear automatically. No port selection, no baud-rate setup.

![Wiring diagram](docs/circuit-diagram.png)

---

## 1. What it does

| Part | Job |
|---|---|
| **IR eye sensor** | Detects whether the eye is open or closed |
| **ESP32-S3 (C++/Arduino)** | Debounces the sensor, counts closes/opens, decides *normal* or *drowsy*, drives the LCD and buzzer, reports everything over USB serial |
| **16x2 LCD** | Shows `Driver: NORMAL` / `DROWSY! WAKE UP!`, close/open counters and the current eye state |
| **Buzzer** | Beeps while the driver is drowsy |
| **Java backend** | Finds the ESP32 on its own, reconnects if it is unplugged, parses the data, keeps the event log (also saved to a CSV file), serves the dashboard and forwards dashboard commands to the ESP32 |
| **Web dashboard** | Live view in any browser: status, counters, event log with date and time, controls |

### Dashboard features

- Animated eye that opens and closes in real time, with a ring that fills as the eyes stay closed (full ring = drowsy)
- Driver status: **alert** or **drowsy** (screen flashes red when drowsy)
- Current date and time
- Number of times eyes **closed**, number of times eyes **opened**, drowsy alerts, longest eyes-closed time
- Last-60-seconds timeline (open / closed / drowsy)
- ESP32 details: connection state, serial port, firmware version, connected since, ESP32 uptime, last data received, packets received, threshold
- Event log with date, time and details, filter by type, download as CSV
- Controls: reset counters, test buzzer, mute buzzer, change the drowsy threshold (1-5 s), alarm sound in the browser, manual serial-port choice
- Light and dark theme follow the system setting
- Works on any device on the same network via `http://<your-PC-IP>:8080` (allow Java through the firewall)

---

## 2. How it fits together

```
IR sensor ─┐                                    ┌── Browser: http://localhost:8080
Buzzer  ───┼── ESP32-S3 ══ USB serial ══ Java backend ──┤   (live updates over Server-Sent Events)
LCD     ───┘   (C++)       115200 baud   (jSerialComm   └── logs/drowsiness-log.csv
                                          + built-in HTTP server)
```

- ESP32 → PC: one text line per message (protocol in section 8).
- Java → browser: pushes every update instantly (Server-Sent Events), so the page never needs refreshing.
- Browser → Java → ESP32: buttons on the page send commands back to the ESP32.

---

## 3. Hardware

| Qty | Part | Notes |
|---|---|---|
| 1 | ESP32-S3 dev board | |
| 1 | IR eye-blink sensor module | 3 pins: VCC, GND, OUT |
| 1 | 16x2 LCD with I2C backpack | Address `0x27` (some are `0x3F`) |
| 1 | Active buzzer (3.3-5 V) | |
| 1 | USB cable that carries **data** | Charge-only cables will not work |
| - | Jumper wires, breadboard | |

### Wiring

| Component | Pin | ESP32-S3 pin |
|---|---|---|
| IR sensor | VCC | 3V3 |
| IR sensor | GND | GND |
| IR sensor | OUT | GPIO 4 |
| Buzzer | + | GPIO 5 |
| Buzzer | - | GND |
| LCD (I2C) | GND | GND |
| LCD (I2C) | VCC | 5V |
| LCD (I2C) | SDA | GPIO 8 |
| LCD (I2C) | SCL | GPIO 9 |

The picture above shows the same connections. Pins are constants at the top of `firmware/DriverDrowsiness/DriverDrowsiness.ino`; if you wire differently, change them there. If your existing build already uses other pins, keep your wiring and just edit those four numbers.

> The LCD backpack is powered from 5 V but talks to a 3.3 V board. This works on most boards. If the LCD misbehaves, use an I2C level shifter.

---

## 4. Software you need

- **Arduino IDE 2.x** with the *esp32 by Espressif* board package, plus the library **LiquidCrystal I2C** (Frank de Brabander)
- **Java JDK 11 or newer** (a JDK, not only a JRE) - check with `javac -version`
- **jSerialComm** (Java serial library) - bundled by Maven, or download the jar once
- Any modern browser (Chrome, Edge, Firefox)

---

## 5. Setup

### Step 1 - Flash the ESP32

1. Open `firmware/DriverDrowsiness/DriverDrowsiness.ino` in Arduino IDE.
2. Tools → Board → **ESP32S3 Dev Module**.
3. If you plug into the board's native **USB** port: Tools → **USB CDC On Boot → Enabled**. (If you use the **UART/COM** port, leave it Disabled.)
4. Select the port and click **Upload**.
5. The LCD shows *Drowsiness Mon. / Starting...* then the live status.
6. Close the Arduino **Serial Monitor** afterwards - only one program can use the port at a time.

### Step 2 - Start the Java backend

Pick **one** of these:

**A. Launcher script (simplest, no Maven)**
1. Download `jSerialComm-2.11.x.jar` from <https://github.com/Fazecast/jSerialComm/releases>, rename it to `jSerialComm.jar` and put it in `backend/lib/`.
2. Windows: double-click `backend/run.bat`. Linux/macOS: `./backend/run.sh`.

**B. Maven**
```
cd backend
mvn package
java -jar target/drowsiness-monitor.jar
```

**C. Eclipse**
1. File → New → Java Project, then copy `backend/src/main/java/drowsiness` into `src`.
2. Right-click project → Build Path → Add External JARs → choose `jSerialComm.jar`.
3. Copy the `web` folder (from `backend/src/main/resources/web`) into the project root so the final path is `<project>/web/index.html`.
4. Run `DrowsinessServer` as a Java Application.

### Step 3 - Open the dashboard

Go to **http://localhost:8080**. Within a few seconds the pill at the top turns green (*ESP32 connected - COMx*) and live values appear. Unplug and replug the ESP32 at any time - it reconnects by itself and the counters start fresh for the new session.

### No hardware? Use the simulator

```
java -cp "out;lib/*" drowsiness.DrowsinessServer --simulate
```
(use `:` instead of `;` on Linux/macOS). It generates realistic blinks and drowsy episodes so you can try every feature.

---

## 6. Using the dashboard

| You see | Meaning |
|---|---|
| Green pill, *ESP32 connected* | Live data is flowing |
| Amber pill, *Waiting for ESP32* | Backend is running, ESP32 not found yet - check cable and port |
| Red pill, *Backend offline* | The Java program is not running |
| **Driver is alert** | Eyes open or only blinking |
| **Driver is drowsy** | Eyes were closed longer than the threshold |
| Ring around the eye | Fills while eyes are closed; full = drowsy |

**Drowsy rule:** the driver becomes *drowsy* when the eyes stay closed for the threshold time (default **2 s**, adjustable in the dashboard). The buzzer beeps until the eyes open again, then the status returns to *normal*. A normal blink (0.1-0.4 s) never triggers it.

**Counters:** *eyes closed* counts every time the eye shuts; *eyes opened* counts every time it opens again.

**Controls:** *Reset counters* zeroes both the page and the ESP32 counters. *Test buzzer* beeps for under a second. *Mute* silences the ESP32 buzzer (status still changes). *Alarm sound in this browser* beeps on the PC when a drowsy alert arrives. *Serial port* lets you force one port instead of auto-detect.

---

## 7. Files

```
drowsiness-monitor/
├── README.md
├── docs/
│   ├── circuit-diagram.svg / .png     wiring diagram
├── firmware/DriverDrowsiness/
│   └── DriverDrowsiness.ino           ESP32-S3 code (C++ / Arduino)
└── backend/
    ├── pom.xml                        Maven build (optional)
    ├── run.bat / run.sh               launchers
    ├── lib/                           put jSerialComm.jar here (launcher scripts)
    ├── src/main/java/drowsiness/DrowsinessServer.java   serial reader + web server
    ├── src/main/resources/web/index.html                the dashboard
    └── logs/drowsiness-log.csv        created automatically - every event with date and time
```

---

## 8. Serial protocol (115200 baud, newline-terminated text)

ESP32 → PC

| Line | Meaning |
|---|---|
| `READY,<firmware>` | Sent at boot and in reply to `PING` |
| `STATE,<OPEN\|CLOSED>,<NORMAL\|DROWSY>,<closedMs>,<uptimeMs>,<thresholdMs>,<muted>` | Heartbeat every 500 ms |
| `EVENT,CLOSED,0` | Eyes just closed |
| `EVENT,OPEN,<ms>` | Eyes just opened after being closed for `<ms>` |
| `EVENT,DROWSY,<ms>` | Eyes closed past the threshold |
| `EVENT,NORMAL,0` | Driver recovered |
| `ACK,<command>` | A command was applied |

PC → ESP32: `PING`, `RESET`, `BUZZER,TEST`, `MUTE,0|1`, `THRESH,<500-10000>`

The backend also understands the plain-text lines of a basic sketch (any line containing "drowsiness"/"alert" is treated as drowsy, "normal" as normal), so an older firmware still shows something while you migrate.

### HTTP endpoints (for your own tools)

`GET /api/state` · `GET /api/events` · `GET /api/ports` · `GET /api/export.csv` · `GET /stream` (live feed) · `POST /api/cmd?c=RESET|TEST|MUTE_ON|MUTE_OFF|THRESH_<ms>` · `POST /api/port?name=COM5|auto`

Command-line options: `--http=9000` (change web port), `--port=COM5` (force serial port), `--simulate`.

---

## 9. Troubleshooting

| Problem | Fix |
|---|---|
| Pill stays amber, "No USB serial port found" | Use a data cable; install the USB driver (CP210x or CH340) if your board needs one; try another USB port |
| "Cannot open COMx - close Serial Monitor" | Close Arduino Serial Monitor, PuTTY or any other program using the port |
| Port found but "No data" | Board shows nothing on `Serial`: for the native USB port enable **USB CDC On Boot**; check baud 115200 |
| Dashboard says OPEN while the eye is shut (reversed) | In the `.ino`, change `#define EYE_CLOSED_LEVEL HIGH` to `LOW` and re-upload |
| LCD blank | Turn the contrast screw on the backpack; try address `0x3F` instead of `0x27` |
| Buzzer silent | Check polarity and that it is an *active* buzzer; check the Mute box |
| Counters jump on one blink | Increase `DEBOUNCE_MS` (default 40) |
| `javac` not found | Install a JDK, not just a JRE |
| Page says *Backend offline* | The Java program is not running or port 8080 is in use - start it with `--http=9000` and open that port |
| Linux: permission denied on `/dev/ttyUSB0` | `sudo usermod -a -G dialout $USER`, then log out and back in |

---

## 10. Ideas to extend

Add a camera-based eye detector, store history in a database, send an SMS or email on a drowsy alert, add a head-nod (MPU6050) sensor, or show a daily drowsiness chart.
