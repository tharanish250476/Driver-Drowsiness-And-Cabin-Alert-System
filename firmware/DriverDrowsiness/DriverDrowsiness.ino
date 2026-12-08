/*
  Driver Drowsiness Monitor - ESP32-S3 firmware (v1.0)

  Hardware : ESP32-S3, IR eye-blink sensor, 16x2 I2C LCD, buzzer
  Libraries: "DIYables_LCD_I2C" - install from Library Manager
  Board    : ESP32S3 Dev Module, USB CDC On Boot = Enabled
             (only needed if you use the board's native "USB" port; leave Disabled for the "UART" port)

  Serial protocol (115200 baud, one text line per message), read by the Java backend:
    ESP32 -> PC   READY,<firmware>
                  STATE,<OPEN|CLOSED>,<NORMAL|DROWSY>,<closedMs>,<uptimeMs>,<thresholdMs>,<muted 0|1>   (every 500 ms)
                  EVENT,CLOSED,0 | EVENT,OPEN,<closedForMs> | EVENT,DROWSY,<ms> | EVENT,NORMAL,0
                  ACK,<command>
    PC -> ESP32   PING | RESET | BUZZER,TEST | MUTE,0|1 | THRESH,<ms>
*/
#include <Wire.h>
#include <DIYables_LCD_I2C.h>

// ---------------- pins - change here if you wired differently ----------------
const uint8_t PIN_IR     = 4;   // IR sensor OUT
const uint8_t PIN_BUZZER = 5;   // buzzer + (active buzzer)
const uint8_t PIN_SDA    = 8;   // LCD SDA
const uint8_t PIN_SCL    = 9;   // LCD SCL
#define LCD_ADDR 0x27           // try 0x3F if the LCD stays blank

// Level at which your IR sensor module reports "eye closed".
// If the dashboard shows OPEN while your eye is shut (and the reverse), swap HIGH <-> LOW.
#define EYE_CLOSED_LEVEL HIGH

#define FW_VERSION      "1.0"
#define DEBOUNCE_MS     120
#define STATE_EVERY_MS  500
#define LCD_EVERY_MS    250

DIYables_LCD_I2C lcd(LCD_ADDR, 16, 2);

bool     eyeClosed = false, drowsy = false, muted = false;
uint32_t closedSince = 0, thresholdMs = 2000;
uint32_t closedCount = 0, openCount = 0;
bool     candidate = false;
uint32_t candidateSince = 0, buzzerTestUntil = 0, lastState = 0, lastLcd = 0;
String   cmdBuf;

bool readEyeClosed() { return digitalRead(PIN_IR) == EYE_CLOSED_LEVEL; }

void sendReady() { Serial.printf("READY,%s\n", FW_VERSION); }

void sendState(uint32_t now) {
  Serial.printf("STATE,%s,%s,%lu,%lu,%lu,%d\n", eyeClosed ? "CLOSED" : "OPEN",
                drowsy ? "DROWSY" : "NORMAL", eyeClosed ? (unsigned long)(now - closedSince) : 0UL,
                (unsigned long)now, (unsigned long)thresholdMs, muted ? 1 : 0);
}

void updateLcd() {
  char l1[20], l2[20];
  snprintf(l1, sizeof(l1), "%-16s", drowsy ? "DROWSY! WAKE UP!" : "Driver: NORMAL");
  snprintf(l2, sizeof(l2), "C:%-3lu O:%-3lu %-4s", (unsigned long)(closedCount % 1000),
           (unsigned long)(openCount % 1000), eyeClosed ? "SHUT" : "OPEN");
  lcd.setCursor(0, 0); lcd.print(l1);
  lcd.setCursor(0, 1); lcd.print(l2);
}

void handleCommand(String c, uint32_t now) {
  c.trim();
  if (c == "PING") { sendReady(); return; }
  if (c == "RESET") { closedCount = openCount = 0; Serial.println("ACK,RESET"); }
  else if (c == "BUZZER,TEST") { buzzerTestUntil = now + 800; Serial.println("ACK,BUZZER,TEST"); }
  else if (c.startsWith("MUTE,")) { muted = c.endsWith("1"); Serial.printf("ACK,%s\n", c.c_str()); }
  else if (c.startsWith("THRESH,")) {
    long v = c.substring(7).toInt();
    if (v >= 500 && v <= 10000) { thresholdMs = v; Serial.printf("ACK,%s\n", c.c_str()); }
  }
}

void setup() {
  Serial.begin(115200);
  pinMode(PIN_IR, INPUT);
  pinMode(PIN_BUZZER, OUTPUT);
  digitalWrite(PIN_BUZZER, LOW);
  Wire.begin(PIN_SDA, PIN_SCL);
  lcd.init();
  lcd.backlight();
  lcd.setCursor(0, 0); lcd.print("Drowsiness Mon. ");
  lcd.setCursor(0, 1); lcd.print("Starting...     ");
  delay(1200);
  eyeClosed = candidate = readEyeClosed();
  closedSince = candidateSince = millis();
  sendReady();
}

void loop() {
  uint32_t now = millis();

  // --- debounced eye sensor ---
  bool raw = readEyeClosed();
  if (raw != candidate) { candidate = raw; candidateSince = now; }
  if (candidate != eyeClosed && now - candidateSince >= DEBOUNCE_MS) {
    eyeClosed = candidate;
    if (eyeClosed) {
      closedSince = now; closedCount++;
      Serial.println("EVENT,CLOSED,0");
    } else {
      openCount++;
      Serial.printf("EVENT,OPEN,%lu\n", (unsigned long)(now - closedSince));
      if (drowsy) { drowsy = false; Serial.println("EVENT,NORMAL,0"); }
    }
    sendState(now);
    updateLcd();
  }

  // --- drowsy rule: eyes shut longer than the threshold ---
  if (eyeClosed && !drowsy && now - closedSince >= thresholdMs) {
    drowsy = true;
    Serial.printf("EVENT,DROWSY,%lu\n", (unsigned long)(now - closedSince));
  }

  // --- buzzer: fast beeps while drowsy (unless muted) or during a test ---
  bool beep = (drowsy && !muted && ((now / 250) % 2 == 0)) || (now < buzzerTestUntil);
  digitalWrite(PIN_BUZZER, beep ? HIGH : LOW);

  // --- commands from the Java backend ---
  while (Serial.available()) {
    char ch = Serial.read();
    if (ch == '\n') { handleCommand(cmdBuf, now); cmdBuf = ""; }
    else if (ch != '\r' && cmdBuf.length() < 40) cmdBuf += ch;
  }

  if (now - lastState >= STATE_EVERY_MS) { lastState = now; sendState(now); }
  if (now - lastLcd >= LCD_EVERY_MS) { lastLcd = now; updateLcd(); }
}
