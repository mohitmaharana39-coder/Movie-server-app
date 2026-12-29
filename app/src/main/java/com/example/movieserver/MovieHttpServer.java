package com.example.movieserver;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import androidx.documentfile.provider.DocumentFile;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MovieHttpServer {
    public static final int PORT = 8000;
    private final Context context;
    private final Uri treeUri;
    private final File thumbDir;
    private ServerSocket serverSocket;
    private volatile boolean running = false;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    public MovieHttpServer(Context context, Uri treeUri) {
        this.context = context.getApplicationContext();
        this.treeUri = treeUri;
        this.thumbDir = new File(this.context.getCacheDir(), "thumbs");
        if (!this.thumbDir.exists()) this.thumbDir.mkdirs();
    }

    public void start() throws IOException {
        if (running) return;
        serverSocket = new ServerSocket(PORT);
        running = true;
        new Thread(() -> {
            while (running) {
                try {
                    Socket client = serverSocket.accept();
                    pool.submit(() -> handleClient(client));
                } catch (IOException e) {
                    if (running) e.printStackTrace();
                }
            }
        }).start();
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
        pool.shutdownNow();
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket;
             BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream()));
             OutputStream out = s.getOutputStream()) {

            String requestLine = reader.readLine();
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String fullPath = parts[1];

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(line.substring(0, idx).trim().toLowerCase(Locale.US),
                            line.substring(idx + 1).trim());
                }
            }

            String path = fullPath;
            Map<String, String> query = new HashMap<>();
            int qIdx = fullPath.indexOf('?');
            if (qIdx >= 0) {
                path = fullPath.substring(0, qIdx);
                String qs = fullPath.substring(qIdx + 1);
                for (String pair : qs.split("&")) {
                    int eq = pair.indexOf('=');
                    if (eq > 0) {
                        String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                        String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                        query.put(k, v);
                    }
                }
            }

            if ("/favicon.ico".equals(path)) {
                out.write("HTTP/1.1 204 No Content\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                return;
            }

            if ("/".equals(path)) {
                byte[] html = buildIndexHtml().getBytes(StandardCharsets.UTF_8);
                sendResponse(out, "200 OK", "text/html; charset=utf-8", html);
                return;
            }

            if ("/player".equals(path)) {
                byte[] html = PLAYER_HTML.getBytes(StandardCharsets.UTF_8);
                sendResponse(out, "200 OK", "text/html; charset=utf-8", html);
                return;
            }

            if ("/sub".equals(path)) {
                DocumentFile sub = findSubtitle(query.get("file"));
                if (sub == null) {
                    sendResponse(out, "404 Not Found", "text/plain", "No sub".getBytes());
                    return;
                }
                sendDocument(out, sub, "text/vtt; charset=utf-8");
                return;
            }

            if ("/thumb".equals(path)) {
                String name = query.get("file");
                DocumentFile df = findVideo(name);
                if (df == null) {
                    sendResponse(out, "404 Not Found", "text/plain", "Not found".getBytes());
                    return;
                }
                File thumb = getOrCreateThumb(df, name);
                if (thumb != null && thumb.exists()) {
                    sendFile(out, thumb, "image/jpeg");
                } else {
                    sendResponse(out, "404 Not Found", "text/plain", "No thumb".getBytes());
                }
                return;
            }

            if ("/video".equals(path)) {
                String name = query.get("file");
                DocumentFile df = findVideo(name);
                if (df == null) {
                    sendResponse(out, "404 Not Found", "text/plain", "Not found".getBytes());
                    return;
                }
                sendVideoStream(out, df, headers.get("range"));
                return;
            }

            sendResponse(out, "404 Not Found", "text/plain", "Not found".getBytes());
        } catch (Exception ignored) {}
    }

    private List<DocumentFile> listVideos() {
        List<DocumentFile> result = new ArrayList<>();
        DocumentFile root = DocumentFile.fromTreeUri(context, treeUri);
        if (root == null) return result;
        for (DocumentFile f : root.listFiles()) {
            if (!f.isFile() || f.getName() == null) continue;
            String low = f.getName().toLowerCase(Locale.US);
            if (low.endsWith(".mp4") || low.endsWith(".mkv") || low.endsWith(".webm") || low.endsWith(".mov")) {
                result.add(f);
            }
        }
        Collections.sort(result, Comparator.comparing(f -> f.getName().toLowerCase(Locale.US)));
        return result;
    }

    private DocumentFile findVideo(String name) {
        if (name == null) return null;
        for (DocumentFile f : listVideos()) {
            if (name.equals(f.getName())) return f;
        }
        return null;
    }

    private DocumentFile findSubtitle(String videoName) {
        if (videoName == null) return null;
        int dot = videoName.lastIndexOf('.');
        String base = dot > 0 ? videoName.substring(0, dot) : videoName;
        String target = base + ".vtt";
        DocumentFile root = DocumentFile.fromTreeUri(context, treeUri);
        if (root == null) return null;
        for (DocumentFile f : root.listFiles()) {
            if (f.isFile() && target.equalsIgnoreCase(f.getName())) return f;
        }
        return null;
    }

    private File getOrCreateThumb(DocumentFile df, String name) {
        File out = new File(thumbDir, Integer.toHexString(name.hashCode()) + ".jpg");
        if (out.exists() && out.length() > 0) return out;
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(context, df.getUri());
            Bitmap bmp = mmr.getFrameAtTime(30_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (bmp == null) bmp = mmr.getFrameAtTime(2_000_000L);
            if (bmp != null) {
                int w = 480;
                int h = Math.max(1, (int) ((float) bmp.getHeight() * w / bmp.getWidth()));
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, w, h, true);
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    scaled.compress(Bitmap.CompressFormat.JPEG, 75, fos);
                }
                return out;
            }
        } catch (Exception ignored) {
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
        return null;
    }

    private String humanSize(long bytes) {
        String[] units = {"B", "KB", "MB", "GB"};
        double val = bytes;
        int i = 0;
        while (val >= 1024 && i < units.length - 1) {
            val /= 1024;
            i++;
        }
        return String.format(Locale.US, "%.1f %s", val, units[i]);
    }

    private String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private String buildIndexHtml() throws IOException {
        StringBuilder cards = new StringBuilder();
        List<DocumentFile> videos = listVideos();
        for (DocumentFile f : videos) {
            String name = f.getName();
            if (name == null) continue;
            String enc = URLEncoder.encode(name, "UTF-8").replace("+", "%20");
            int dot = name.lastIndexOf('.');
            String ext = dot > 0 ? name.substring(dot + 1).toUpperCase(Locale.US) : "VID";
            String title = dot > 0 ? name.substring(0, dot).replace('.', ' ') : name;
            String badgeCls = "MP4".equals(ext) ? "mp4" : "other";
            cards.append("<a class=\"card\" href=\"/player?file=").append(enc).append("\">")
                    .append("<div class=\"thumb-wrap\">")
                    .append("<img src=\"/thumb?file=").append(enc).append("\" loading=\"lazy\" onerror=\"this.style.display='none'\">")
                    .append("<span class=\"badge ").append(badgeCls).append("\">").append(ext).append("</span>")
                    .append("</div>")
                    .append("<div class=\"meta\">")
                    .append("<div class=\"title\">").append(escapeHtml(title)).append("</div>")
                    .append("<div class=\"size\">").append(humanSize(f.length())).append("</div>")
                    .append("</div></a>");
        }
        if (videos.isEmpty()) {
            cards.append("<p>No video files found in selected folder.</p>");
        }
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>Movies</title><style>"
                + "*{box-sizing:border-box}body{margin:0;padding:24px;background:#0d0f14;color:#f1f5f9;font-family:sans-serif}"
                + "h1{margin:0 0 20px;font-size:24px}.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(240px,1fr));gap:18px}"
                + ".card{display:block;text-decoration:none;color:inherit;background:#171b24;border-radius:10px;overflow:hidden;border:3px solid transparent}"
                + ".card:hover,.card:focus{border-color:#3b82f6;outline:none}"
                + ".thumb-wrap{position:relative;width:100%;aspect-ratio:16/9;background:#000}"
                + ".thumb-wrap img{width:100%;height:100%;object-fit:cover;display:block}"
                + ".badge{position:absolute;top:8px;right:8px;padding:3px 8px;border-radius:5px;font-size:12px;font-weight:bold;background:#475569}"
                + ".badge.mp4{background:#16a34a}.meta{padding:12px}.title{font-size:15px;line-height:1.3}.size{margin-top:6px;font-size:12px;color:#94a3b8}"
                + "</style></head><body><h1>Movies</h1><div class=\"grid\">"
                + cards + "</div></body></html>";
    }

    private void sendResponse(OutputStream out, String status, String contentType, byte[] body) throws IOException {
        String header = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private void sendDocument(OutputStream out, DocumentFile df, String contentType) throws IOException {
        long len = df.length();
        String header = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + len + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.UTF_8));
        try (InputStream is = context.getContentResolver().openInputStream(df.getUri())) {
            if (is == null) return;
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
        }
        out.flush();
    }

    private void sendFile(OutputStream out, File file, String contentType) throws IOException {
        long len = file.length();
        String header = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + len + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.UTF_8));
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) > 0) out.write(buf, 0, n);
        }
        out.flush();
    }

    private void sendVideoStream(OutputStream out, DocumentFile df, String rangeHeader) throws IOException {
        long size = df.length();
        long start = 0;
        long end = size - 1;
        boolean partial = false;
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            String[] r = rangeHeader.substring(6).split("-", 2);
            try {
                if (!r[0].isEmpty()) start = Long.parseLong(r[0]);
                if (r.length > 1 && !r[1].isEmpty()) end = Math.min(Long.parseLong(r[1]), size - 1);
                partial = true;
            } catch (NumberFormatException ignored) {}
        }
        long contentLength = Math.max(0, end - start + 1);
        String name = df.getName() == null ? "" : df.getName().toLowerCase(Locale.US);
        String ctype = name.endsWith(".mp4") ? "video/mp4"
                : name.endsWith(".webm") ? "video/webm"
                : name.endsWith(".mkv") ? "video/x-matroska" : "application/octet-stream";

        StringBuilder hdr = new StringBuilder();
        hdr.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n")
                .append("Content-Type: ").append(ctype).append("\r\n")
                .append("Accept-Ranges: bytes\r\n")
                .append("Content-Length: ").append(contentLength).append("\r\n");
        if (partial) {
            hdr.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(size).append("\r\n");
        }
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));

        ContentResolver resolver = context.getContentResolver();
        try (InputStream is = resolver.openInputStream(df.getUri())) {
            if (is == null) return;
            long toSkip = start;
            while (toSkip > 0) {
                long skipped = is.skip(toSkip);
                if (skipped <= 0) break;
                toSkip -= skipped;
            }
            byte[] buf = new byte[65536];
            long remaining = contentLength;
            while (remaining > 0) {
                int read = is.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (read <= 0) break;
                out.write(buf, 0, read);
                remaining -= read;
            }
        }
        out.flush();
    }

    private static final String PLAYER_HTML =
            "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Player</title><style>"
                    + "*{box-sizing:border-box}body{margin:0;background:#000;color:#fff;font-family:sans-serif;overflow:hidden}"
                    + "video{width:100vw;height:100vh;object-fit:contain;background:#000;display:block}"
                    + "#bar{position:fixed;bottom:0;left:0;right:0;background:rgba(0,0,0,.78);padding:14px 20px;transition:opacity .3s}"
                    + "#bar.hidden{opacity:0;pointer-events:none}.row{display:flex;gap:12px;align-items:center}.top{margin-bottom:10px}"
                    + "#seek{flex:1;height:8px}#time{font-size:14px;min-width:110px;text-align:right;color:#cbd5e1}"
                    + "#msg{position:fixed;top:14px;left:50%;transform:translateX(-50%);background:rgba(0,0,0,.8);padding:8px 14px;border-radius:6px;font-size:14px;display:none}"
                    + "button,a.btn{padding:8px 16px;font-size:15px;border:2px solid transparent;border-radius:6px;background:#1e293b;color:#fff;text-decoration:none}"
                    + "button:focus,a.btn:focus{background:#2563eb;border-color:#93c5fd;outline:none}</style></head>"
                    + "<body><video id=\"v\" autoplay playsinline preload=\"metadata\" crossorigin=\"anonymous\">"
                    + "<track id=\"sub\" kind=\"subtitles\" label=\"Subtitles\" default></video>"
                    + "<div id=\"msg\"></div><div id=\"bar\">"
                    + "<div class=\"row top\"><input id=\"seek\" type=\"range\" min=\"0\" value=\"0\" step=\"1\"><span id=\"time\">0:00 / 0:00</span></div>"
                    + "<div class=\"row\"><a class=\"btn\" href=\"/\">Back</a><button id=\"pp\">Pause</button>"
                    + "<button id=\"rw\">-15s</button><button id=\"ff\">+15s</button>"
                    + "<button id=\"subBtn\">Sub: On</button><button id=\"fs\">Full</button></div></div>"
                    + "<script>"
                    + "const v=document.getElementById('v'),bar=document.getElementById('bar'),seek=document.getElementById('seek'),"
                    + "timeEl=document.getElementById('time'),pp=document.getElementById('pp'),msg=document.getElementById('msg'),"
                    + "sub=document.getElementById('sub'),subBtn=document.getElementById('subBtn');"
                    + "const f=new URLSearchParams(location.search).get('file')||'';"
                    + "const key='pos_'+f;let t,stallT,lastSave=0,subOn=true;"
                    + "function note(s){msg.textContent=s;msg.style.display='block';setTimeout(()=>msg.style.display='none',2500);}"
                    + "function fmt(s){if(!isFinite(s))return'0:00';s=Math.floor(s);const h=Math.floor(s/3600),m=Math.floor((s%3600)/60),"
                    + "sec=String(s%60).padStart(2,'0');return h?h+':'+String(m).padStart(2,'0')+':'+sec:m+':'+sec;}"
                    + "function drawUi(){seek.max=v.duration||0;seek.value=v.currentTime;timeEl.textContent=fmt(v.currentTime)+' / '+fmt(v.duration);}"
                    + "function show(){bar.classList.remove('hidden');drawUi();clearTimeout(t);if(!v.paused)t=setTimeout(()=>bar.classList.add('hidden'),3000);}"
                    + "if(f){v.src='/video?file='+encodeURIComponent(f);sub.src='/sub?file='+encodeURIComponent(f);}"
                    + "subBtn.onclick=()=>{if(!v.textTracks||!v.textTracks.length)return;subOn=!subOn;v.textTracks[0].mode=subOn?'showing':'hidden';subBtn.textContent='Sub: '+(subOn?'On':'Off');show();};"
                    + "v.onloadedmetadata=()=>{const saved=Number(localStorage.getItem(key)||0);if(saved>10&&saved<(v.duration||0)-10){v.currentTime=saved;note('Resumed at '+fmt(saved));}if(v.textTracks&&v.textTracks.length)v.textTracks[0].mode=subOn?'showing':'hidden';};"
                    + "v.ontimeupdate=()=>{const now=Date.now();if(now-lastSave>5000&&v.currentTime>5){localStorage.setItem(key,Math.floor(v.currentTime));lastSave=now;}if(!bar.classList.contains('hidden'))drawUi();};"
                    + "function clearStall(){clearTimeout(stallT);}"
                    + "function armStall(){clearStall();if(v.paused)return;stallT=setTimeout(()=>{if(!v.paused&&v.readyState<3){const s=Math.floor(v.currentTime);localStorage.setItem(key,s);note('Recovering stream...');v.load();v.onloadedmetadata=()=>{v.currentTime=s;v.play().catch(()=>{});};}},8000);}"
                    + "v.onwaiting=armStall;v.onstalled=armStall;v.onplaying=clearStall;v.onpause=()=>{clearStall();pp.textContent='Play';show();};"
                    + "v.onplay=()=>{pp.textContent='Pause';show();};v.onended=()=>{localStorage.removeItem(key);};"
                    + "seek.oninput=()=>{v.currentTime=Number(seek.value);show();};"
                    + "pp.onclick=()=>v.paused?v.play():v.pause();"
                    + "document.getElementById('rw').onclick=()=>{v.currentTime=Math.max(0,v.currentTime-15);show();};"
                    + "document.getElementById('ff').onclick=()=>{v.currentTime=Math.min(v.duration||0,v.currentTime+15);show();};"
                    + "document.getElementById('fs').onclick=()=>{document.fullscreenElement?document.exitFullscreen():document.documentElement.requestFullscreen();};"
                    + "document.onmousemove=show;document.onclick=show;"
                    + "document.onkeydown=e=>{show();if(e.key==='Enter'||e.key===' ')v.paused?v.play():v.pause();"
                    + "else if(e.key==='ArrowRight')v.currentTime+=15;else if(e.key==='ArrowLeft')v.currentTime-=15;"
                    + "else if(e.key==='Backspace'||e.key==='Escape')location.href='/';};show();"
                    + "</script></body></html>";
}
