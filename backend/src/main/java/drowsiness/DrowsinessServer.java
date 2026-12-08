package drowsiness;

import com.fazecast.jSerialComm.SerialPort;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * Driver Drowsiness Monitor - Java backend.
 *
 * - Finds the ESP32-S3 on any USB serial port automatically and reconnects if it is unplugged.
 * - Parses the ESP32 text protocol (READY / STATE / EVENT / ACK).
 * - Serves the web dashboard and a live stream (Server-Sent Events) on http://localhost:8080
 * - Forwards dashboard commands (reset, buzzer test, mute, threshold) to the ESP32.
 *
 * Run with "--simulate" to test the dashboard without hardware.
 */
public class DrowsinessServer {

    static final int BAUD = 115200;
    static int httpPort = 8080;
    static boolean simulate = false;

    // ---------- shared state (guarded by LOCK) ----------
    static final Object LOCK = new Object();
    static boolean connected = false;
    static String portName = "", message = "Looking for the ESP32...", firmware = "-";
    static String eye = "-", status = "WAITING";
    static long closedCount, openCount, drowsyAlerts, closedMs, longestMs, uptimeMs, packets;
    static long lastData = 0, connectedAt = 0, thresholdMs = 2000;
    static boolean muted = false;

    static volatile String forcedPort = "";
    static volatile SerialPort activePort;

    static final Deque<Ev> events = new ArrayDeque<>();
    static long nextId = 1;
    static final List<OutputStream> clients = new CopyOnWriteArrayList<>();

    // ---------- events ----------
    static class Ev {
        long id, ts, ms;
        String type, text;

        String json() {
            return "{\"id\":" + id + ",\"ts\":" + ts + ",\"type\":\"" + type + "\",\"text\":\"" + esc(text)
                    + "\",\"ms\":" + ms + "}";
        }
    }

    static void addEvent(String type, String text, long ms) {
        Ev e = new Ev();
        synchronized (LOCK) {
            e.id = nextId++;
            e.ts = System.currentTimeMillis();
            e.type = type;
            e.text = text;
            e.ms = ms;
            events.addFirst(e);
            while (events.size() > 500) events.removeLast();
        }
        appendCsv(e);
        broadcast("event", e.json());
    }

    static void appendCsv(Ev e) {
        try {
            Path p = Paths.get("logs", "drowsiness-log.csv");
            Files.createDirectories(p.getParent());
            boolean fresh = !Files.exists(p);
            LocalDateTime t = LocalDateTime.ofInstant(Instant.ofEpochMilli(e.ts), ZoneId.systemDefault());
            try (BufferedWriter w = Files.newBufferedWriter(p, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                if (fresh) w.write("date,time,type,detail,duration_ms\n");
                w.write(t.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")) + ","
                        + t.format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "," + e.type + ",\""
                        + e.text.replace("\"", "'") + "\"," + e.ms + "\n");
            }
        } catch (IOException ignored) {
            // logging must never stop the monitor
        }
    }

    // ---------- JSON helpers ----------
    static String esc(String s) {
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 32) b.append(' ');
            else b.append(c);
        }
        return b.toString();
    }

    static String stateJson() {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            boolean live = connected && (now - lastData) < 3000;
            String st = !connected ? "OFFLINE" : (live ? status : "NO DATA");
            return "{\"serverTime\":" + now + ",\"connected\":" + connected + ",\"live\":" + live
                    + ",\"simulate\":" + simulate + ",\"port\":\"" + esc(portName) + "\",\"message\":\"" + esc(message)
                    + "\",\"firmware\":\"" + esc(firmware) + "\",\"eye\":\"" + eye + "\",\"status\":\"" + st
                    + "\",\"closedCount\":" + closedCount + ",\"openCount\":" + openCount
                    + ",\"drowsyAlerts\":" + drowsyAlerts + ",\"closedMs\":" + closedMs
                    + ",\"longestMs\":" + longestMs + ",\"thresholdMs\":" + thresholdMs
                    + ",\"muted\":" + muted + ",\"uptimeMs\":" + uptimeMs + ",\"lastData\":" + lastData
                    + ",\"connectedAt\":" + connectedAt + ",\"packets\":" + packets + "}";
        }
    }

    static void pushState() {
        broadcast("state", stateJson());
    }

    static void broadcast(String name, String json) {
        byte[] b = ("event: " + name + "\ndata: " + json + "\n\n").getBytes(StandardCharsets.UTF_8);
        for (OutputStream o : clients) {
            try {
                synchronized (o) {
                    o.write(b);
                    o.flush();
                }
            } catch (IOException ex) {
                clients.remove(o);
                try { o.close(); } catch (IOException ignored) { }
            }
        }
    }

    // ---------- ESP32 protocol ----------
    /** Returns true if the line was recognised as ESP32 output. */
    static boolean handleLine(String line, long now) {
        String[] p = line.split(",");
        try {
            switch (p[0].trim().toUpperCase()) {
                case "READY":
                    synchronized (LOCK) {
                        if (p.length > 1) firmware = p[1].trim();
                        lastData = now;
                        packets++;
                    }
                    addEvent("SYSTEM", "ESP32 ready (firmware " + firmware + ")", 0);
                    pushState();
                    return true;
                case "STATE":
                    synchronized (LOCK) {
                        eye = p[1].trim().toUpperCase();
                        status = p[2].trim().toUpperCase();
                        closedMs = Long.parseLong(p[3].trim());
                        uptimeMs = Long.parseLong(p[4].trim());
                        thresholdMs = Long.parseLong(p[5].trim());
                        muted = p[6].trim().equals("1");
                        lastData = now;
                        packets++;
                    }
                    pushState();
                    return true;
                case "EVENT":
                    return handleEvent(p[1].trim().toUpperCase(), p.length > 2 ? Long.parseLong(p[2].trim()) : 0, now);
                case "ACK":
                    synchronized (LOCK) { lastData = now; packets++; }
                    addEvent("SYSTEM", "ESP32 confirmed: " + line.substring(4).trim(), 0);
                    return true;
                default:
                    return legacy(line, now);
            }
        } catch (RuntimeException ex) {
            return false; // malformed line (e.g. partial read right after boot) - ignore
        }
    }

    static boolean handleEvent(String type, long ms, long now) {
        synchronized (LOCK) {
            lastData = now;
            packets++;
            switch (type) {
                case "CLOSED": closedCount++; break;
                case "OPEN": openCount++; if (ms > longestMs) longestMs = ms; break;
                case "DROWSY": drowsyAlerts++; if (ms > longestMs) longestMs = ms; break;
                case "NORMAL": break;
                default: return false;
            }
        }
        String text = type.equals("CLOSED") ? "Eyes closed"
                : type.equals("OPEN") ? "Eyes opened (closed for " + ms + " ms)"
                : type.equals("DROWSY") ? "DROWSY - eyes closed too long" : "Driver back to normal";
        addEvent(type, text, ms);
        pushState();
        return true;
    }

    static long legacyClosedAt = 0;

    /** Understands the plain-text lines of the first firmware version. */
    static boolean legacy(String line, long now) {
        String l = line.toLowerCase();
        if (l.contains("drows") || l.contains("alert")) {
            synchronized (LOCK) {
                if (!"CLOSED".equals(eye)) {
                    closedCount++;
                    legacyClosedAt = now;
                }
                status = "DROWSY"; eye = "CLOSED"; lastData = now; packets++;
            }
            return handleEvent("DROWSY", 0, now);
        }
        if (l.contains("normal")) {
            long dur = 0;
            synchronized (LOCK) {
                if ("CLOSED".equals(eye)) {
                    openCount++;
                    if (legacyClosedAt > 0) {
                        dur = now - legacyClosedAt;
                        if (dur > longestMs) longestMs = dur;
                    }
                }
                status = "NORMAL"; eye = "OPEN"; lastData = now; packets++;
            }
            return handleEvent("NORMAL", dur, now);
        }
        return false;
    }

    static boolean send(String line) {
        if (simulate) { simCommand(line); return true; }
        SerialPort sp = activePort;
        if (sp == null || !sp.isOpen()) return false;
        byte[] b = (line + "\n").getBytes(StandardCharsets.US_ASCII);
        return sp.writeBytes(b, b.length) >= 0;
    }

    // ---------- serial connection ----------
    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    static void setMessage(String m) {
        synchronized (LOCK) { message = m; }
        pushState();
    }

    static List<SerialPort> candidates(String lastGood) {
        List<SerialPort> out = new ArrayList<>();
        for (SerialPort sp : SerialPort.getCommPorts()) {
            String sys = sp.getSystemPortName();
            String d = (sp.getDescriptivePortName() + " " + sys).toLowerCase();
            if (!forcedPort.isEmpty()) {
                if (sys.equalsIgnoreCase(forcedPort)) out.add(sp);
                continue;
            }
            if (d.contains("bluetooth") || sys.startsWith("ttyS")) continue;
            out.add(sp);
        }
        out.sort((a, b) -> score(a, lastGood) - score(b, lastGood));
        return out;
    }

    static int score(SerialPort sp, String lastGood) {
        String d = (sp.getDescriptivePortName() + " " + sp.getSystemPortName()).toLowerCase();
        if (sp.getSystemPortName().equals(lastGood)) return 0;
        for (String k : new String[]{"cp210", "ch34", "ch91", "usb", "esp", "jtag", "acm", "uart"}) {
            if (d.contains(k)) return 1;
        }
        return 2;
    }

    static void serialLoop() {
        String lastGood = "";
        while (true) {
            try {
                List<SerialPort> list = candidates(lastGood);
                if (list.isEmpty()) {
                    setMessage(forcedPort.isEmpty()
                            ? "No USB serial port found. Plug in the ESP32 with a data cable."
                            : "Port " + forcedPort + " not found.");
                    sleep(1500);
                    continue;
                }
                for (SerialPort sp : list) {
                    setMessage("Trying " + sp.getSystemPortName() + "...");
                    if (session(sp)) lastGood = sp.getSystemPortName();
                }
                sleep(1000);
            } catch (Exception e) {
                setMessage("Serial error: " + e.getMessage());
                sleep(1500);
            }
        }
    }

    /** Opens one port, waits for ESP32 data, then streams until the link drops. */
    static boolean session(SerialPort sp) {
        sp.setComPortParameters(BAUD, 8, SerialPort.ONE_STOP_BIT, SerialPort.NO_PARITY);
        sp.setComPortTimeouts(SerialPort.TIMEOUT_NONBLOCKING, 0, 0);
        if (!sp.openPort()) {
            setMessage("Cannot open " + sp.getSystemPortName() + " - close Serial Monitor / other programs using it.");
            sleep(800);
            return false;
        }
        activePort = sp;
        StringBuilder sb = new StringBuilder();
        byte[] buf = new byte[256];
        long start = System.currentTimeMillis(), lastRx = start, lastPing = 0;
        boolean verified = false;
        try {
            while (true) {
                long now = System.currentTimeMillis();
                int avail = sp.bytesAvailable();
                if (avail < 0) break; // cable pulled
                if (avail > 0) {
                    int n = sp.readBytes(buf, Math.min(avail, buf.length));
                    if (n < 0) break;
                    for (int i = 0; i < n; i++) {
                        char c = (char) (buf[i] & 0xff);
                        if (c == '\n') {
                            String line = sb.toString().trim();
                            sb.setLength(0);
                            if (!line.isEmpty() && handleLine(line, now)) {
                                lastRx = now;
                                if (!verified) { verified = true; goLive(sp, now); }
                            }
                        } else if (c != '\r' && sb.length() < 200) {
                            sb.append(c);
                        }
                    }
                } else {
                    Thread.sleep(15);
                }
                if (!verified) {
                    if (now - start > 6000) break;           // nothing sensible here
                    if (now - lastPing > 2000) { send("PING"); lastPing = now; }
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            activePort = null;
            sp.closePort();
            if (verified) goOffline();
        }
        return verified;
    }

    static void goLive(SerialPort sp, long now) {
        synchronized (LOCK) {
            connected = true;
            portName = sp.getSystemPortName();
            message = "Connected to ESP32 on " + portName;
            closedCount = openCount = drowsyAlerts = longestMs = 0;
            connectedAt = now;
        }
        addEvent("SYSTEM", "ESP32 connected on " + sp.getSystemPortName(), 0);
        pushState();
    }

    static void goOffline() {
        synchronized (LOCK) {
            connected = false;
            eye = "-";
            status = "OFFLINE";
            message = "ESP32 disconnected - waiting for it to come back...";
        }
        addEvent("SYSTEM", "ESP32 disconnected", 0);
        pushState();
    }

    // ---------- commands from the dashboard ----------
    /** Returns null on success, otherwise an error message. */
    static String command(String c) {
        if (!connected) return "ESP32 is not connected.";
        String wire;
        switch (c) {
            case "RESET":
                synchronized (LOCK) { closedCount = openCount = drowsyAlerts = longestMs = 0; }
                wire = "RESET";
                break;
            case "TEST": wire = "BUZZER,TEST"; break;
            case "MUTE_ON": wire = "MUTE,1"; break;
            case "MUTE_OFF": wire = "MUTE,0"; break;
            default:
                if (c.startsWith("THRESH_")) {
                    try {
                        long ms = Long.parseLong(c.substring(7));
                        if (ms < 500 || ms > 10000) return "Threshold must be 500-10000 ms.";
                        wire = "THRESH," + ms;
                        break;
                    } catch (NumberFormatException e) { return "Bad threshold."; }
                }
                return "Unknown command.";
        }
        if (!send(wire)) return "Could not write to the ESP32.";
        addEvent("SYSTEM", "Command sent: " + wire, 0);
        pushState();
        return null;
    }

    // ---------- simulator (no hardware needed) ----------
    static boolean simMuted = false;
    static long simThresh = 2000;

    static void simCommand(String l) {
        String[] p = l.split(",");
        if (p[0].equals("MUTE")) simMuted = p[1].equals("1");
        if (p[0].equals("THRESH")) simThresh = Long.parseLong(p[1]);
        handleLine("ACK," + l, System.currentTimeMillis());
    }

    static void simLoop() {
        Random r = new Random();
        long boot = System.currentTimeMillis();
        synchronized (LOCK) { connected = true; portName = "SIMULATOR"; message = "Simulator running (no hardware)"; connectedAt = boot; }
        handleLine("READY,sim", boot);
        boolean closed = false, drowsy = false;
        long closedAt = 0, nextToggle = boot + 2000, lastState = 0;
        while (true) {
            long now = System.currentTimeMillis();
            if (now >= nextToggle) {
                if (!closed) {
                    closed = true; closedAt = now;
                    handleLine("EVENT,CLOSED,0", now);
                    nextToggle = now + (r.nextInt(100) < 15 ? 2300 + r.nextInt(1500) : 120 + r.nextInt(300));
                } else {
                    closed = false;
                    handleLine("EVENT,OPEN," + (now - closedAt), now);
                    if (drowsy) { drowsy = false; handleLine("EVENT,NORMAL,0", now); }
                    nextToggle = now + 800 + r.nextInt(3000);
                }
            }
            if (closed && !drowsy && now - closedAt >= simThresh) {
                drowsy = true;
                handleLine("EVENT,DROWSY," + (now - closedAt), now);
            }
            if (now - lastState >= 500) {
                lastState = now;
                handleLine("STATE," + (closed ? "CLOSED" : "OPEN") + "," + (drowsy ? "DROWSY" : "NORMAL") + ","
                        + (closed ? now - closedAt : 0) + "," + (now - boot) + "," + simThresh + "," + (simMuted ? 1 : 0), now);
            }
            sleep(50);
        }
    }

    // ---------- HTTP ----------
    static Map<String, String> query(HttpExchange ex) {
        Map<String, String> m = new HashMap<>();
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return m;
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            try {
                if (i > 0) m.put(kv.substring(0, i), URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
            } catch (java.io.UnsupportedEncodingException ignored) { }
        }
        return m;
    }

    static void reply(HttpExchange ex, int code, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.getResponseHeaders().set("Access-Control-Allow-Private-Network", "true");
        ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        ex.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
        if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(204, -1);
            ex.close();
            return;
        }
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(code, body.length);
        try (OutputStream o = ex.getResponseBody()) { o.write(body); }
    }

    static void json(HttpExchange ex, int code, String body) throws IOException {
        reply(ex, code, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    static byte[] loadIndex() throws IOException {
        for (String f : new String[]{"web/index.html", "src/main/resources/web/index.html",
                "backend/src/main/resources/web/index.html"}) {
            Path p = Paths.get(f);
            if (Files.exists(p)) return Files.readAllBytes(p);
        }
        try (InputStream in = DrowsinessServer.class.getResourceAsStream("/web/index.html")) {
            if (in != null) return in.readAllBytes();
        }
        return "<h1>web/index.html not found</h1>".getBytes(StandardCharsets.UTF_8);
    }

    static void startHttp() throws IOException {
        HttpServer s = HttpServer.create(new InetSocketAddress(httpPort), 0);
        s.setExecutor(Executors.newCachedThreadPool());

        s.createContext("/", ex -> {
            if (!ex.getRequestURI().getPath().equals("/") && !ex.getRequestURI().getPath().equals("/index.html")) {
                json(ex, 404, "{\"error\":\"not found\"}");
                return;
            }
            reply(ex, 200, "text/html; charset=utf-8", loadIndex());
        });
        s.createContext("/api/state", ex -> json(ex, 200, stateJson()));
        s.createContext("/api/events", ex -> {
            StringBuilder b = new StringBuilder("[");
            synchronized (LOCK) {
                boolean first = true;
                for (Ev e : events) { if (!first) b.append(','); b.append(e.json()); first = false; }
            }
            json(ex, 200, b.append(']').toString());
        });
        s.createContext("/api/ports", ex -> {
            StringBuilder b = new StringBuilder("[");
            SerialPort[] all = SerialPort.getCommPorts();
            for (int i = 0; i < all.length; i++) {
                if (i > 0) b.append(',');
                b.append("{\"name\":\"").append(esc(all[i].getSystemPortName())).append("\",\"desc\":\"")
                        .append(esc(all[i].getDescriptivePortName())).append("\"}");
            }
            json(ex, 200, b.append(']').toString());
        });
        s.createContext("/api/port", ex -> {
            String n = query(ex).getOrDefault("name", "");
            forcedPort = n.equalsIgnoreCase("auto") ? "" : n;
            json(ex, 200, "{\"ok\":true}");
        });
        s.createContext("/api/cmd", ex -> {
            String err = command(query(ex).getOrDefault("c", ""));
            json(ex, err == null ? 200 : 409, err == null ? "{\"ok\":true}" : "{\"ok\":false,\"error\":\"" + esc(err) + "\"}");
        });
        s.createContext("/api/export.csv", ex -> {
            StringBuilder b = new StringBuilder("date,time,type,detail,duration_ms\n");
            synchronized (LOCK) {
                for (Ev e : events) {
                    LocalDateTime t = LocalDateTime.ofInstant(Instant.ofEpochMilli(e.ts), ZoneId.systemDefault());
                    b.append(t.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))).append(',')
                            .append(t.format(DateTimeFormatter.ofPattern("HH:mm:ss"))).append(',').append(e.type)
                            .append(",\"").append(e.text.replace("\"", "'")).append("\",").append(e.ms).append('\n');
                }
            }
            ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=drowsiness-events.csv");
            reply(ex, 200, "text/csv; charset=utf-8", b.toString().getBytes(StandardCharsets.UTF_8));
        });
        s.createContext("/stream", ex -> {
            ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            ex.getResponseHeaders().set("Access-Control-Allow-Private-Network", "true");
            ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, OPTIONS");
            if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
                ex.sendResponseHeaders(204, -1);
                ex.close();
                return;
            }
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            ex.sendResponseHeaders(200, 0);
            OutputStream o = ex.getResponseBody();
            clients.add(o);
            try {
                synchronized (o) {
                    o.write(("event: state\ndata: " + stateJson() + "\n\n").getBytes(StandardCharsets.UTF_8));
                    o.flush();
                }
                while (clients.contains(o)) {            // keep-alive so proxies/browsers never time out
                    Thread.sleep(10000);
                    synchronized (o) { o.write(": ping\n\n".getBytes(StandardCharsets.UTF_8)); o.flush(); }
                }
            } catch (IOException | InterruptedException ignored) {
                // browser closed the tab
            } finally {
                clients.remove(o);
                ex.close();
            }
        });
        s.start();
    }

    public static void main(String[] args) throws Exception {
        for (String a : args) {
            if (a.equals("--simulate")) simulate = true;
            if (a.startsWith("--http=")) httpPort = Integer.parseInt(a.substring(7));
            if (a.startsWith("--port=")) forcedPort = a.substring(7);
        }
        startHttp();
        System.out.println("==============================================");
        System.out.println(" Driver Drowsiness Monitor");
        System.out.println(" Open the dashboard:  http://localhost:" + httpPort);
        System.out.println(simulate ? " Mode: SIMULATOR (no ESP32 needed)"
                : " Mode: live - plug in the ESP32, it connects automatically");
        System.out.println("==============================================");
        Thread t = new Thread(simulate ? DrowsinessServer::simLoop : DrowsinessServer::serialLoop, "serial");
        t.setDaemon(false);
        t.start();
        // periodic heartbeat so the dashboard notices "no data" states quickly
        Thread tick = new Thread(() -> {
            while (true) { sleep(1000); pushState(); }
        }, "tick");
        tick.setDaemon(true);
        tick.start();
    }
}
