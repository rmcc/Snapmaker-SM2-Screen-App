package fabscreen.libraries.legacy.server.http;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import fabscreen.libraries.legacy.BaseApplication;
import fabscreen.libraries.legacy.data.Constants;
import fabscreen.libraries.legacy.data.Model;
import fabscreen.libraries.legacy.data.print.MachinePrintJobState;
import fabscreen.libraries.legacy.data.serial.fabpacket.FabPacketContent;
import fabscreen.libraries.legacy.lib.LogHelper;

public class SockJsWebSocketProxy {
    private static final String WS_MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final SockJsWebSocketProxy INSTANCE = new SockJsWebSocketProxy();

    public static SockJsWebSocketProxy getInstance() {
        return INSTANCE;
    }

    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private ExecutorService pool;

    public synchronized void start(InetAddress bindAddr, int externalPort, int internalPort) {
        if (running) return;
        running = true;
        pool = Executors.newCachedThreadPool();
        pool.execute(() -> {
            try {
                serverSocket = new ServerSocket();
                serverSocket.setReuseAddress(true);
                serverSocket.bind(bindAddr != null
                        ? new InetSocketAddress(bindAddr, externalPort)
                        : new InetSocketAddress(externalPort));
                while (running) {
                    Socket client = serverSocket.accept();
                    client.setTcpNoDelay(true);
                    client.setSoTimeout(60_000);
                    pool.execute(() -> handleClient(client, internalPort));
                }
            } catch (IOException e) {
                if (running) LogHelper.log(e);
            }
        });
    }

    public synchronized void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
        if (pool != null) pool.shutdownNow();
    }

    private void handleClient(Socket client, int internalPort) {
        try {
            InputStream in = new java.io.BufferedInputStream(client.getInputStream(), 8192);
            byte[] headerBytes = readHeaderBlock(in);
            if (headerBytes == null || headerBytes.length == 0) {
                client.close();
                return;
            }

            String headers = new String(headerBytes, StandardCharsets.ISO_8859_1);
            String wsKey = extractHeader(headers, "Sec-WebSocket-Key");
            boolean isUpgrade = headers.toLowerCase().contains("upgrade: websocket") && wsKey != null;

            if (isUpgrade) {
                client.setSoTimeout(0);
                String firstLine = headers.split("\r\n")[0];
                boolean rawWs = firstLine.contains(" /sockjs/websocket ") || firstLine.contains(" /sockjs/websocket?");
                handleWebSocket(client, in, wsKey, rawWs);
            } else {
                proxyHttp(client, in, headerBytes, internalPort);
            }
        } catch (Exception e) {
            try { client.close(); } catch (IOException ignored) {}
        }
    }

    private void proxyHttp(Socket client, InputStream clientIn, byte[] initialBytes, int internalPort) {
        try (Socket backend = new Socket()) {
            backend.setTcpNoDelay(true);
            backend.setSoTimeout(60_000);
            backend.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), internalPort), 5000);
            OutputStream backOut = backend.getOutputStream();
            InputStream backIn = backend.getInputStream();
            OutputStream clientOut = client.getOutputStream();

            String clientIp = client.getInetAddress() != null
                    ? client.getInetAddress().getHostAddress() : null;

            pool.execute(() -> forwardHttpRequests(initialBytes, clientIn, backOut, backend, clientIp));
            pipe(backIn, clientOut, client);
        } catch (Exception e) {
            try { client.close(); } catch (IOException ignored) {}
        }
    }

    private void forwardHttpRequests(byte[] firstHeaders, InputStream clientIn,
                                     OutputStream backOut, Socket backend, String clientIp) {
        try {
            byte[] headerBytes = firstHeaders;
            while (headerBytes != null && headerBytes.length > 0) {
                String rawHeaders = new String(headerBytes, StandardCharsets.ISO_8859_1);
                long contentLength = parseContentLength(rawHeaders);
                byte[] modifiedHeaders = injectForwardedFor(rawHeaders, clientIp);

                backOut.write(modifiedHeaders);
                if (contentLength > 0) {
                    copyExactBytes(clientIn, backOut, contentLength);
                }
                backOut.flush();

                headerBytes = readHeaderBlock(clientIn);
            }
        } catch (IOException ignored) {
        } finally {
            try { backend.close(); } catch (IOException ignored) {}
        }
    }

    private byte[] readHeaderBlock(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev3 = 0, prev2 = 0, prev1 = 0, b;
        while ((b = in.read()) != -1) {
            buf.write(b);
            if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') {
                return buf.toByteArray();
            }
            if (buf.size() > 16384) {
                return buf.toByteArray();
            }
            prev3 = prev2;
            prev2 = prev1;
            prev1 = b;
        }
        return buf.size() > 0 ? buf.toByteArray() : null;
    }

    private long parseContentLength(String headers) {
        for (String line : headers.split("\r\n")) {
            if (line.toLowerCase().startsWith("content-length:")) {
                try {
                    return Long.parseLong(line.substring("content-length:".length()).trim());
                } catch (NumberFormatException ignored) {
                    return 0L;
                }
            }
        }
        return 0L;
    }

    private void copyExactBytes(InputStream in, OutputStream out, long remaining) throws IOException {
        byte[] buf = new byte[8192];
        while (remaining > 0) {
            int toRead = (int) Math.min(buf.length, remaining);
            int n = in.read(buf, 0, toRead);
            if (n == -1) throw new IOException("Unexpected EOF in request body");
            out.write(buf, 0, n);
            remaining -= n;
        }
    }

    private byte[] injectForwardedFor(String rawHeaders, String clientIp) {
        if (clientIp == null || clientIp.isEmpty()) {
            return rawHeaders.getBytes(StandardCharsets.ISO_8859_1);
        }
        int endIdx = rawHeaders.indexOf("\r\n\r\n");
        if (endIdx < 0) {
            return rawHeaders.getBytes(StandardCharsets.ISO_8859_1);
        }
        String modified = rawHeaders.substring(0, endIdx)
                + "\r\nX-Forwarded-For: " + clientIp
                + rawHeaders.substring(endIdx);
        return modified.getBytes(StandardCharsets.ISO_8859_1);
    }

    private void pipe(InputStream in, OutputStream out, Socket closeOnEnd) {
        byte[] buf = new byte[8192];
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        } finally {
            try { closeOnEnd.close(); } catch (IOException ignored) {}
        }
    }

    private void handleWebSocket(Socket client, InputStream in, String wsKey, boolean rawWs) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((wsKey.trim() + WS_MAGIC).getBytes(StandardCharsets.UTF_8));
            String accept = Base64.encodeToString(digest, Base64.NO_WRAP);
            String clientIp = client.getInetAddress() != null ? client.getInetAddress().getHostAddress() : "unknown IP";

            OutputStream out = new java.io.BufferedOutputStream(client.getOutputStream(), 8192);
            String handshake = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            out.write(handshake.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            if (!rawWs) sendTextFrame(out, "o");
            sendPayload(out, rawWs, buildConnectedJson(false));

            final boolean[] open = {true};
            final boolean[] authed = {false};
            final long[] lastLogSeq = {LOG_SEQ.get()};

            pool.execute(() -> {
                try {
                    while (running && open[0] && !client.isClosed()) {
                        int b0 = in.read();
                        if (b0 == -1) break;
                        int opcode = b0 & 0x0F;
                        int b1 = in.read();
                        if (b1 == -1) break;
                        boolean masked = (b1 & 0x80) != 0;
                        long len = b1 & 0x7F;
                        if (len == 126) {
                            len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
                        } else if (len == 127) {
                            len = 0;
                            for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xFF);
                        }
                        byte[] mask = new byte[4];
                        if (masked) readFully(in, mask);
                        byte[] payload = new byte[(int) len];
                        if (len > 0) readFully(in, payload);
                        if (masked) {
                            for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i % 4];
                        }

                        if (opcode == 0x8) {
                            synchronized (out) {
                                out.write(0x88);
                                out.write(0x00);
                                out.flush();
                            }
                            break;
                        } else if (opcode == 0x9) {
                            synchronized (out) {
                                out.write(0x8A);
                                out.write(payload.length);
                                out.write(payload);
                                out.flush();
                            }
                        } else if (opcode == 0x1 && payload.length > 0) {
                            JSONObject clientMsg = unwrapClientJson(new String(payload, StandardCharsets.UTF_8));
                            if (clientMsg != null && clientMsg.has("auth")) {
                                String authStr = clientMsg.optString("auth", "");
                                int colonIdx = authStr.indexOf(':');
                                String token = colonIdx >= 0 ? authStr.substring(colonIdx + 1) : authStr;
                                OctoPrintAuthManager authMgr = OctoPrintAuthManager.getInstance();
                                if (authMgr.isSessionValid(token) || authMgr.authorize(token, clientIp)) {
                                    authed[0] = true;
                                    sendPayload(out, rawWs, buildConnectedJson(true));
                                    sendPayload(out, rawWs, buildHistoryJson());
                                    sendPayload(out, rawWs, buildCurrentJson(lastLogSeq));
                                } else {
                                    sendPayload(out, rawWs, buildConnectedJson(false));
                                }
                            }
                        }
                    }
                } catch (IOException ignored) {
                } finally {
                    open[0] = false;
                    try { client.close(); } catch (IOException ignored) {}
                }
            });

            while (running && open[0] && !client.isClosed()) {
                Thread.sleep(1000L);
                if (!open[0] || client.isClosed()) break;
                if (authed[0]) {
                    sendPayload(out, rawWs, buildCurrentJson(lastLogSeq));
                } else if (!rawWs) {
                    sendTextFrame(out, "h");
                }
            }
        } catch (Exception ignored) {
        } finally {
            try { client.close(); } catch (IOException ignored) {}
        }
    }

    private JSONObject unwrapClientJson(String raw) {
        try {
            String trimmed = raw.trim();
            if (trimmed.startsWith("[")) {
                JSONArray arr = new JSONArray(trimmed);
                if (arr.length() > 0) {
                    return new JSONObject(arr.getString(0));
                }
                return null;
            }
            return new JSONObject(trimmed);
        } catch (Exception e) {
            return null;
        }
    }

    private void sendPayload(OutputStream out, boolean rawWs, String json) throws IOException {
        if (rawWs) {
            sendTextFrame(out, json);
        } else {
            sendTextFrame(out, "a" + new JSONArray().put(json).toString());
        }
    }

    private void sendTextFrame(OutputStream out, String text) throws IOException {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        synchronized (out) {
            out.write(0x81);
            if (data.length <= 125) {
                out.write(data.length);
            } else if (data.length <= 65535) {
                out.write(126);
                out.write((data.length >> 8) & 0xFF);
                out.write(data.length & 0xFF);
            } else {
                out.write(127);
                for (int i = 7; i >= 0; i--) out.write((int) ((data.length >> (8 * i)) & 0xFF));
            }
            out.write(data);
            out.flush();
        }
    }

    private void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n == -1) throw new IOException("EOF");
            off += n;
        }
    }

    private String extractHeader(String headers, String name) {
        String lower = name.toLowerCase() + ":";
        for (String line : headers.split("\r\n")) {
            if (line.toLowerCase().startsWith(lower)) {
                return line.substring(lower.length()).trim();
            }
        }
        return null;
    }

    private String buildConnectedJson(boolean authenticated) {
        try {
            JSONObject c = new JSONObject();
            c.put("version", "1.10.2");
            c.put("display_version", "1.10.2");
            c.put("branch", "master");
            c.put("plugin_hash", "snapmaker");
            c.put("config_hash", "snapmaker");
            c.put("debug", false);
            c.put("safe_mode", false);
            if (authenticated) {
                c.put("user", "snapmaker");
                c.put("permissions", new JSONArray()
                        .put("ADMIN")
                        .put("CONTROL")
                        .put("FILES_UPLOAD")
                        .put("PRINT")
                        .put("STATUS")
                        .put("SETTINGS_READ")
                        .put("CONNECTION"));
            } else {
                c.put("user", JSONObject.NULL);
                c.put("permissions", new JSONArray());
            }
            return new JSONObject().put("connected", c).toString();
        } catch (JSONException e) {
            return "{\"connected\":{}}";
        }
    }

    private String buildHistoryJson() {
        return buildStatePayload("history", null);
    }

    private String buildCurrentJson(long[] lastLogSeq) {
        return buildStatePayload("current", lastLogSeq);
    }

    private String buildStatePayload(String rootKey, long[] lastLogSeq) {
        try {
            Model model = BaseApplication.getInstance().getModel();
            FabPacketContent.MachineStatus status = model.getMachineController().getMachineStatus();
            MachinePrintJobState jobState = model.getPrintController().getPrintJobState();
            boolean isPaused = jobState == MachinePrintJobState.PRINT_JOB_STATE_PAUSED;
            boolean isPrinting = !isPaused && MachinePrintJobState.isStatePrinting(jobState.getValue());
            boolean isError = model.getMachineController().isEmergencyStopTriggered();
            boolean active = isPrinting || isPaused;

            JSONArray logsArray = new JSONArray();
            if ("current".equals(rootKey) && lastLogSeq != null) {
                long maxSeq = lastLogSeq[0];
                for (LogEntry entry : SERIAL_LOGS) {
                    if (entry.seq > maxSeq) {
                        logsArray.put(entry.line);
                        maxSeq = entry.seq;
                    }
                }
                lastLogSeq[0] = maxSeq;
            }

            JSONObject flags = new JSONObject()
                    .put("operational", !isError)
                    .put("paused", isPaused)
                    .put("printing", isPrinting)
                    .put("cancelling", jobState == MachinePrintJobState.PRINT_JOB_STATE_STOPPING)
                    .put("pausing", jobState == MachinePrintJobState.PRINT_JOB_STATE_PAUSING)
                    .put("sdReady", true)
                    .put("error", isError)
                    .put("ready", !isPrinting && !isPaused && !isError)
                    .put("closedOrError", isError);

            JSONObject stateObj = new JSONObject()
                    .put("text", isError ? "Error" : (isPaused ? "Paused" : (isPrinting ? "Printing" : "Operational")))
                    .put("error", isError ? "Emergency stop triggered" : "")
                    .put("flags", flags);

            String rawFileName = active ? model.getWorkspace().getFileName() : null;
            String fileName = rawFileName != null ? new java.io.File(rawFileName).getName() : null;
            long[] fileMeta = getJobFileMeta(model, active, fileName);
            long fileSize = fileMeta[0];
            long fileDate = fileMeta[1];
            float estTime = active ? model.getWorkspace().getEstimatedTime() : 0f;
            float p = active ? Math.max(0f, Math.min(1.0f, model.getPrintController().getProgress())) : 0f;
            int elapsed = active ? model.getPrintController().getTickCounter().getCount() : 0;
            int remaining = active ? (int) ((1 - p) * elapsed + (1 - p) * (1 - p) * estTime) : 0;
            long filePos = (active && fileSize > 0) ? (long) (p * fileSize) : 0L;

            JSONObject filament = new JSONObject()
                    .put("tool0", new JSONObject().put("length", 0).put("volume", 0));

            long nowSec = System.currentTimeMillis() / 1000L;

            JSONObject fileObj = new JSONObject()
                    .put("name", fileName != null ? fileName : JSONObject.NULL)
                    .put("path", fileName != null ? fileName : JSONObject.NULL)
                    .put("display", fileName != null ? fileName : JSONObject.NULL)
                    .put("origin", "local")
                    .put("size", (active && fileSize > 0) ? fileSize : JSONObject.NULL)
                    .put("date", (active && fileDate > 0) ? fileDate : JSONObject.NULL);

            JSONObject jobObj = new JSONObject()
                    .put("file", fileObj)
                    .put("estimatedPrintTime", estTime)
                    .put("averagePrintTime", JSONObject.NULL)
                    .put("lastPrintTime", JSONObject.NULL)
                    .put("filament", filament)
                    .put("user", "snapmaker");

            JSONObject progressObj = new JSONObject()
                    .put("completion", active ? (p * 100.0f) : JSONObject.NULL)
                    .put("filepos", active ? filePos : JSONObject.NULL)
                    .put("printTime", active ? elapsed : JSONObject.NULL)
                    .put("printTimeLeft", active ? remaining : JSONObject.NULL);

            boolean isDual = model.getMachineController().getHeadType() == Constants.HEAD_3DP_DUAL_EXTRUDER;

            JSONObject tempEntry = new JSONObject()
                    .put("time", System.currentTimeMillis() / 1000L)
                    .put("tool0", new JSONObject()
                            .put("actual", status.headTemperature)
                            .put("target", status.headTargetTemperature)
                            .put("offset", 0))
                    .put("bed", new JSONObject()
                            .put("actual", status.bedTemperature)
                            .put("target", status.bedTargetTemperature)
                            .put("offset", 0));

            JSONObject offsets = new JSONObject()
                    .put("tool0", 0)
                    .put("bed", 0);

            if (isDual) {
                tempEntry.put("tool1", new JSONObject()
                        .put("actual", status.extruder1Temperature)
                        .put("target", status.extruder1TargetTemperature)
                        .put("offset", 0));
                offsets.put("tool1", 0);
            }

            JSONObject payload = new JSONObject()
                    .put("state", stateObj)
                    .put("job", jobObj)
                    .put("progress", progressObj)
                    .put("temps", new JSONArray().put(tempEntry))
                    .put("offsets", offsets)
                    .put("logs", logsArray)
                    .put("messages", new JSONArray())
                    .put("busyFiles", new JSONArray())
                    .put("currentZ", status.z)
                    .put("serverTime", nowSec);

            return new JSONObject().put(rootKey, payload).toString();
        } catch (Throwable t) {
            return "{\"" + rootKey + "\":{}}";
        }
    }

    private static volatile String cachedJobFileName = null;
    private static volatile long cachedJobFileSize = 0L;
    private static volatile long cachedJobFileDate = 0L;

    public static long[] getJobFileMeta(Model model, boolean active, String baseFileName) {
        if (!active || baseFileName == null) {
            cachedJobFileName = null;
            cachedJobFileSize = 0L;
            cachedJobFileDate = 0L;
            return new long[]{0L, 0L};
        }
        if (!baseFileName.equals(cachedJobFileName)) {
            java.io.File f = new java.io.File(model.getFilesDir(), baseFileName);
            if (f.exists()) {
                cachedJobFileSize = f.length();
                cachedJobFileDate = f.lastModified() / 1000L;
            } else {
                cachedJobFileSize = 0L;
                cachedJobFileDate = 0L;
            }
            cachedJobFileName = baseFileName;
        }
        return new long[]{cachedJobFileSize, cachedJobFileDate};
    }

    private static final class LogEntry {
        final long seq;
        final String line;
        LogEntry(long seq, String line) {
            this.seq = seq;
            this.line = line;
        }
    }

    private static final java.util.concurrent.atomic.AtomicLong LOG_SEQ =
            new java.util.concurrent.atomic.AtomicLong(0);
    private static final java.util.concurrent.ConcurrentLinkedDeque<LogEntry> SERIAL_LOGS =
            new java.util.concurrent.ConcurrentLinkedDeque<>();

    public static void logSerial(String line) {
        if (line == null || line.isEmpty()) return;
        long seq = LOG_SEQ.incrementAndGet();
        SERIAL_LOGS.offerLast(new LogEntry(seq, line));
        while (SERIAL_LOGS.size() > 200) {
            SERIAL_LOGS.pollFirst();
        }
    }
}
