package app.sayagyi.voice;

import android.content.res.AssetManager;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Loopback-only static server for the WebView UI and the TTS engine page.
 *   /            -> assets/www/index.html
 *   /tts/models/<voice>/<file> -> <filesDir>/models/tts/<voice>/<file>
 * Everything else is served from assets/www/.
 * Responses carry COOP/COEP so the engine page is cross-origin isolated and
 * onnxruntime-web can use SharedArrayBuffer + WASM threads.
 */
public final class LocalServer {
    private static final String TAG = "SayaHttp";

    private final ServerSocket socket;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final AssetManager assets;
    private final File filesDir;
    private final File modelsDir;

    public LocalServer(AssetManager assets, File filesDir) throws IOException {
        this.assets = assets;
        this.filesDir = filesDir;
        this.modelsDir = new File(filesDir, "models");
        this.socket = new ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(this::acceptLoop, "sayagyi-http");
        t.setDaemon(true);
        t.start();
    }

    public int port() {
        return socket.getLocalPort();
    }

    public String url(String path) {
        return "http://127.0.0.1:" + port() + path;
    }

    public void close() {
        try { socket.close(); } catch (IOException ignored) {}
        pool.shutdownNow();
    }

    private void acceptLoop() {
        while (!socket.isClosed()) {
            try {
                final Socket client = socket.accept();
                pool.execute(() -> handle(client));
            } catch (IOException e) {
                if (!socket.isClosed()) Log.w(TAG, "accept: " + e.getMessage());
            }
        }
    }

    private void handle(Socket client) {
        try (Socket s = client) {
            s.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            // Drain headers
            while (true) {
                String h = readLine(in);
                if (h == null || h.isEmpty()) break;
            }

            String[] parts = requestLine.split(" ");
            if (parts.length < 2 || !parts[0].equals("GET")) {
                sendText(out, 405, "text/plain", "Method Not Allowed");
                return;
            }
            String rawPath = parts[1];
            int q = rawPath.indexOf('?');
            if (q >= 0) rawPath = rawPath.substring(0, q);
            String path;
            try {
                path = URLDecoder.decode(rawPath, "UTF-8");
            } catch (Exception e) {
                path = rawPath;
            }
            if (path.contains("..")) {
                sendText(out, 403, "text/plain", "Forbidden");
                return;
            }
            if (path.equals("/")) path = "/index.html";

            if (path.startsWith("/tts/models/")) {
                String rel = path.substring("/tts/models/".length());
                File f = new File(new File(modelsDir, "tts"), rel);
                if (!f.isFile()) {
                    sendText(out, 404, "text/plain", "Not found: " + rel);
                    return;
                }
                sendFile(out, f);
                return;
            }

            String assetPath = "www" + path;
            try {
                InputStream as = assets.open(assetPath);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                int n;
                while ((n = as.read(buf)) > 0) bos.write(buf, 0, n);
                as.close();
                byte[] data = bos.toByteArray();
                sendBytes(out, 200, mime(assetPath), data);
            } catch (IOException e) {
                sendText(out, 404, "text/plain", "Not found: " + path);
            }
        } catch (Exception e) {
            Log.w(TAG, "handle: " + e);
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') sb.append((char) c);
            if (sb.length() > 8192) break;
        }
        return c == -1 && sb.length() == 0 ? null : sb.toString();
    }

    private void sendFile(OutputStream out, File f) throws IOException {
        long len = f.length();
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 200 OK\r\n");
        h.append("Content-Type: ").append(mime(f.getName())).append("\r\n");
        h.append("Content-Length: ").append(len).append("\r\n");
        h.append("Accept-Ranges: none\r\n");
        appendCommonHeaders(h);
        out.write(h.toString().getBytes(StandardCharsets.UTF_8));
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = fis.read(buf)) > 0) out.write(buf, 0, n);
        }
        out.flush();
    }

    private void sendBytes(OutputStream out, int code, String type, byte[] data) throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(code == 200 ? " OK" : " ERR").append("\r\n");
        h.append("Content-Type: ").append(type).append("\r\n");
        h.append("Content-Length: ").append(data.length).append("\r\n");
        appendCommonHeaders(h);
        out.write(h.toString().getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.flush();
    }

    private void sendText(OutputStream out, int code, String type, String text) throws IOException {
        sendBytes(out, code, type, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void appendCommonHeaders(StringBuilder h) {
        h.append("Cross-Origin-Opener-Policy: same-origin\r\n");
        h.append("Cross-Origin-Embedder-Policy: require-corp\r\n");
        h.append("Cross-Origin-Resource-Policy: same-origin\r\n");
        h.append("Cache-Control: no-store\r\n");
        h.append("Connection: close\r\n\r\n");
    }

    private static String mime(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".html") || n.endsWith(".htm")) return "text/html; charset=utf-8";
        if (n.endsWith(".js") || n.endsWith(".mjs")) return "text/javascript; charset=utf-8";
        if (n.endsWith(".css")) return "text/css; charset=utf-8";
        if (n.endsWith(".json")) return "application/json; charset=utf-8";
        if (n.endsWith(".wasm")) return "application/wasm";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".txt") || n.endsWith(".md")) return "text/plain; charset=utf-8";
        if (n.endsWith(".onnx") || n.endsWith(".bin") || n.endsWith(".gguf")) return "application/octet-stream";
        return "application/octet-stream";
    }
}
