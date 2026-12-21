package ru.yandex.station.saver;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Полноэкранный низколатентный MPEG-TS (H.264) видеоплеер без звука (mute)
 * с автоматическим переподключением при обрыве потока.
 */
public class LiveStreamActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "LiveStream";
    private static final String DEFAULT_URL = "http://192.168.100.16:8080/live.ts";

    private SurfaceView surfaceView;
    private volatile boolean running = false;
    private volatile Surface activeSurface = null;
    private Thread workerThread;
    private String streamUrl = DEFAULT_URL;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);

        parseUrl(getIntent());

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
        );
        root.addView(surfaceView, lp);
        setContentView(root);

        surfaceView.getHolder().addCallback(this);
        hideBars();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String oldUrl = streamUrl;
        parseUrl(intent);
        if (!oldUrl.equals(streamUrl) && activeSurface != null) {
            stopWorker();
            startWorker(activeSurface);
        }
    }

    private void parseUrl(Intent intent) {
        if (intent != null) {
            String u = intent.getStringExtra("url");
            if (u != null && !u.trim().isEmpty()) {
                streamUrl = u.trim();
                return;
            }
            if (intent.getDataString() != null && intent.getDataString().startsWith("http")) {
                streamUrl = intent.getDataString();
                return;
            }
        }
        streamUrl = DEFAULT_URL;
    }

    private void hideBars() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        );
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideBars();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        activeSurface = holder.getSurface();
        startWorker(activeSurface);
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        activeSurface = holder.getSurface();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        activeSurface = null;
        stopWorker();
    }

    @Override
    protected void onStop() {
        super.onStop();
        stopWorker();
        finish();
    }

    @Override
    protected void onDestroy() {
        stopWorker();
        super.onDestroy();
    }

    private synchronized void startWorker(final Surface surface) {
        stopWorker();
        running = true;
        workerThread = new Thread(new Runnable() {
            @Override
            public void run() {
                runLoop(surface);
            }
        }, "LiveTSPlayer");
        workerThread.start();
    }

    private synchronized void stopWorker() {
        running = false;
        if (workerThread != null) {
            workerThread.interrupt();
            try {
                workerThread.join(1500);
            } catch (InterruptedException ignored) {
            }
            workerThread = null;
        }
    }

    private void runLoop(Surface surface) {
        while (running) {
            Socket socket = null;
            MediaCodec codec = null;
            try {
                Log.i(TAG, "Connecting to " + streamUrl);
                URL u = new URL(streamUrl);
                String host = u.getHost();
                int port = u.getPort() > 0 ? u.getPort() : 80;
                String path = u.getFile();
                if (path == null || path.isEmpty()) path = "/";

                socket = new Socket();
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(4000);
                socket.connect(new InetSocketAddress(host, port), 4000);

                OutputStream os = socket.getOutputStream();
                String req = "GET " + path + " HTTP/1.1\r\n"
                        + "Host: " + host + ":" + port + "\r\n"
                        + "User-Agent: StationLive/1.0\r\n"
                        + "Connection: close\r\n\r\n";
                os.write(req.getBytes("US-ASCII"));
                os.flush();

                BufferedInputStream bis = new BufferedInputStream(socket.getInputStream(), 16384);
                String statusLine = readHeaderLine(bis);
                if (statusLine == null || !statusLine.contains("200")) {
                    throw new IOException("Bad HTTP status: " + statusLine);
                }

                boolean chunked = false;
                while (true) {
                    String hdr = readHeaderLine(bis);
                    if (hdr == null || hdr.isEmpty()) break;
                    String low = hdr.toLowerCase();
                    if (low.startsWith("transfer-encoding:") && low.contains("chunked")) {
                        chunked = true;
                    }
                }

                InputStream tsIn = chunked ? new ChunkedInputStream(bis) : bis;
                Log.i(TAG, "Connected (chunked=" + chunked + "), streaming...");

                codec = decodeTsStream(tsIn, surface);
            } catch (Throwable t) {
                if (running) {
                    Log.w(TAG, "Stream interrupted: " + t.getMessage());
                }
            } finally {
                if (codec != null) {
                    try { codec.stop(); } catch (Throwable ignored) {}
                    try { codec.release(); } catch (Throwable ignored) {}
                }
                if (socket != null) {
                    try { socket.close(); } catch (Throwable ignored) {}
                }
            }

            if (running) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    private MediaCodec decodeTsStream(InputStream in, Surface surface) throws IOException {
        byte[] pkt = new byte[188];
        ByteArrayOutputStream pesBuf = new ByteArrayOutputStream(131072);
        boolean pesActive = false;

        int pmtPid = -1;
        int videoPid = -1;

        byte[] sps = null;
        byte[] pps = null;
        MediaCodec codec = null;
        MediaCodec.BufferInfo outInfo = new MediaCodec.BufferInfo();
        long frameIndex = 0;

        while (running) {
            // Синхронизация на 0x47
            int b = in.read();
            if (b < 0) throw new EOFException("Stream EOF");
            while (b != 0x47) {
                if (!running) return codec;
                b = in.read();
                if (b < 0) throw new EOFException("Stream EOF");
            }
            pkt[0] = 0x47;
            readFully(in, pkt, 1, 187);

            boolean pusi = (pkt[1] & 0x40) != 0;
            int pid = ((pkt[1] & 0x1F) << 8) | (pkt[2] & 0xFF);
            int afc = (pkt[3] >> 4) & 0x03;
            if ((afc & 0x01) == 0) continue; // нет payload

            int off = 4;
            if ((afc & 0x02) != 0) {
                int afl = pkt[4] & 0xFF;
                off += 1 + afl;
            }
            if (off >= 188) continue;

            // PAT (PID 0)
            if (pid == 0 && pmtPid < 0) {
                int p = off;
                if (pusi) p += 1 + (pkt[p] & 0xFF);
                if (p + 12 <= 188 && (pkt[p] & 0xFF) == 0x00) {
                    int secLen = ((pkt[p + 1] & 0x0F) << 8) | (pkt[p + 2] & 0xFF);
                    int end = Math.min(188, p + 3 + secLen - 4);
                    for (int pos = p + 8; pos + 4 <= end; pos += 4) {
                        int progNum = ((pkt[pos] & 0xFF) << 8) | (pkt[pos + 1] & 0xFF);
                        int candidate = ((pkt[pos + 2] & 0x1F) << 8) | (pkt[pos + 3] & 0xFF);
                        if (progNum != 0) {
                            pmtPid = candidate;
                            Log.i(TAG, "PAT -> PMT PID=" + pmtPid);
                            break;
                        }
                    }
                }
                continue;
            }

            // PMT -> ищем H.264 (stream_type 0x1B)
            if (pid == pmtPid && videoPid < 0) {
                int p = off;
                if (pusi) p += 1 + (pkt[p] & 0xFF);
                if (p + 12 <= 188 && (pkt[p] & 0xFF) == 0x02) {
                    int secLen = ((pkt[p + 1] & 0x0F) << 8) | (pkt[p + 2] & 0xFF);
                    int progInfoLen = ((pkt[p + 10] & 0x0F) << 8) | (pkt[p + 11] & 0xFF);
                    int pos = p + 12 + progInfoLen;
                    int end = Math.min(188, p + 3 + secLen - 4);
                    while (pos + 5 <= end) {
                        int streamType = pkt[pos] & 0xFF;
                        int elemPid = ((pkt[pos + 1] & 0x1F) << 8) | (pkt[pos + 2] & 0xFF);
                        int esInfoLen = ((pkt[pos + 3] & 0x0F) << 8) | (pkt[pos + 4] & 0xFF);
                        if (streamType == 0x1B) {
                            videoPid = elemPid;
                            Log.i(TAG, "PMT -> H.264 Video PID=" + videoPid);
                            break;
                        }
                        pos += 5 + esInfoLen;
                    }
                }
                continue;
            }

            // Фоллбэк: если PAT/PMT ещё не пришёл, но видим Video PES (00 00 01 E0..EF)
            if (videoPid < 0 && pusi && off + 9 <= 188
                    && pkt[off] == 0 && pkt[off + 1] == 0 && pkt[off + 2] == 1
                    && (pkt[off + 3] & 0xF0) == 0xE0) {
                videoPid = pid;
                Log.i(TAG, "Fallback -> Video PID=" + videoPid);
            }

            if (pid != videoPid) continue; // Игнорируем аудио и все остальные PID (mute!)

            if (pusi) {
                if (pesActive && pesBuf.size() > 0) {
                    byte[] au = pesBuf.toByteArray();
                    pesBuf.reset();

                    // Извлекаем SPS/PPS и проверяем keyframe
                    byte[][] spsPps = extractSpsPps(au);
                    if (spsPps[0] != null) sps = spsPps[0];
                    if (spsPps[1] != null) pps = spsPps[1];
                    boolean isIdr = hasIdr(au);

                    if (codec == null && sps != null && pps != null && isIdr) {
                        codec = initDecoder(surface, sps, pps);
                    }

                    if (codec != null) {
                        feedAndDrain(codec, au, frameIndex++ * 40000L, isIdr, outInfo);
                    }
                }

                // Парсим заголовок нового PES
                if (off + 9 <= 188 && pkt[off] == 0 && pkt[off + 1] == 0 && pkt[off + 2] == 1) {
                    int pesHdrLen = pkt[off + 8] & 0xFF;
                    int payloadStart = off + 9 + pesHdrLen;
                    pesActive = true;
                    pesBuf.reset();
                    if (payloadStart < 188) {
                        pesBuf.write(pkt, payloadStart, 188 - payloadStart);
                    }
                } else {
                    pesActive = false;
                }
            } else if (pesActive) {
                if (pesBuf.size() < 2 * 1024 * 1024) {
                    pesBuf.write(pkt, off, 188 - off);
                } else {
                    pesBuf.reset();
                    pesActive = false;
                }
            }
        }
        return codec;
    }

    private MediaCodec initDecoder(Surface surface, byte[] sps, byte[] pps) throws IOException {
        Log.i(TAG, "Initializing H.264 MediaCodec (SPS=" + sps.length + "B, PPS=" + pps.length + "B)");
        MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", 1920, 1080);
        fmt.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
        fmt.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024);

        MediaCodec codec = MediaCodec.createDecoderByType("video/avc");
        codec.configure(fmt, surface, null, 0);
        codec.start();
        return codec;
    }

    private void feedAndDrain(MediaCodec codec, byte[] au, long ptsUs, boolean isIdr, MediaCodec.BufferInfo outInfo) {
        int inIdx = codec.dequeueInputBuffer(20000);
        if (inIdx >= 0) {
            ByteBuffer inBuf = codec.getInputBuffer(inIdx);
            if (inBuf != null) {
                inBuf.clear();
                if (au.length <= inBuf.capacity()) {
                    inBuf.put(au);
                    int flags = isIdr ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                    codec.queueInputBuffer(inIdx, 0, au.length, ptsUs, flags);
                } else {
                    codec.queueInputBuffer(inIdx, 0, 0, ptsUs, 0);
                }
            }
        }

        // Мгновенно выводим все готовые кадры на HDMI без задержки
        while (true) {
            int outIdx = codec.dequeueOutputBuffer(outInfo, 0);
            if (outIdx >= 0) {
                codec.releaseOutputBuffer(outIdx, true);
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat of = codec.getOutputFormat();
                final int vw = of.containsKey(MediaFormat.KEY_WIDTH) ? of.getInteger(MediaFormat.KEY_WIDTH) : 1920;
                final int vh = of.containsKey(MediaFormat.KEY_HEIGHT) ? of.getInteger(MediaFormat.KEY_HEIGHT) : 1080;
                Log.i(TAG, "Output format changed: " + vw + "x" + vh);
                adjustAspect(vw, vh);
            } else {
                break;
            }
        }
    }

    private void adjustAspect(final int videoW, final int videoH) {
        if (videoW <= 0 || videoH <= 0) return;
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                View parent = (View) surfaceView.getParent();
                if (parent == null) return;
                int pw = parent.getWidth();
                int ph = parent.getHeight();
                if (pw <= 0 || ph <= 0) return;

                float videoAspect = (float) videoW / (float) videoH;
                float screenAspect = (float) pw / (float) ph;
                int targetW = pw;
                int targetH = ph;
                if (videoAspect > screenAspect) {
                    targetH = Math.round(pw / videoAspect);
                } else {
                    targetW = Math.round(ph * videoAspect);
                }
                FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER);
                surfaceView.setLayoutParams(lp);
            }
        });
    }

    private static byte[][] extractSpsPps(byte[] data) {
        byte[] sps = null;
        byte[] pps = null;
        int i = 0;
        int n = data.length;
        while (i < n - 4) {
            int scLen = startCodeLen(data, i);
            if (scLen == 0) {
                i++;
                continue;
            }
            int nalStart = i + scLen;
            if (nalStart >= n) break;
            int nalType = data[nalStart] & 0x1F;
            int next = findNextStartCode(data, nalStart + 1);
            if (nalType == 7) {
                sps = withStartCode(data, nalStart, next - nalStart);
            } else if (nalType == 8) {
                pps = withStartCode(data, nalStart, next - nalStart);
            }
            i = next;
        }
        return new byte[][]{sps, pps};
    }

    private static boolean hasIdr(byte[] data) {
        int i = 0;
        int n = data.length;
        while (i < n - 4) {
            int scLen = startCodeLen(data, i);
            if (scLen > 0) {
                int nalStart = i + scLen;
                if (nalStart < n && (data[nalStart] & 0x1F) == 5) {
                    return true;
                }
                i = nalStart + 1;
            } else {
                i++;
            }
        }
        return false;
    }

    private static int startCodeLen(byte[] d, int i) {
        if (i + 3 < d.length && d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) return 3;
        if (i + 4 < d.length && d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0 && d[i + 3] == 1) return 4;
        return 0;
    }

    private static int findNextStartCode(byte[] d, int from) {
        for (int i = from; i < d.length - 3; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && (d[i + 2] == 1 || (i + 3 < d.length && d[i + 2] == 0 && d[i + 3] == 1))) {
                return i;
            }
        }
        return d.length;
    }

    private static byte[] withStartCode(byte[] src, int off, int len) {
        byte[] out = new byte[4 + len];
        out[0] = 0; out[1] = 0; out[2] = 0; out[3] = 1;
        System.arraycopy(src, off, out, 4, len);
        return out;
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int r = in.read(buf, off + total, len - total);
            if (r < 0) throw new EOFException("Unexpected EOF");
            total += r;
        }
    }

    private static String readHeaderLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int prev = -1;
        while (true) {
            int c = in.read();
            if (c < 0) return baos.size() == 0 ? null : baos.toString("US-ASCII");
            if (c == '\n') {
                byte[] bytes = baos.toByteArray();
                int end = (bytes.length > 0 && prev == '\r') ? bytes.length - 1 : bytes.length;
                return new String(bytes, 0, end, "US-ASCII");
            }
            baos.write(c);
            prev = c;
        }
    }

    /** Декодер HTTP Transfer-Encoding: chunked для живого потока. */
    private static class ChunkedInputStream extends InputStream {
        private final InputStream in;
        private int remaining = 0;
        private boolean eof = false;

        ChunkedInputStream(InputStream in) {
            this.in = in;
        }

        private boolean nextChunk() throws IOException {
            String line = readHeaderLine(in);
            while (line != null && line.isEmpty()) {
                line = readHeaderLine(in);
            }
            if (line == null) {
                eof = true;
                return false;
            }
            int semi = line.indexOf(';');
            if (semi >= 0) line = line.substring(0, semi);
            remaining = Integer.parseInt(line.trim(), 16);
            if (remaining <= 0) {
                eof = true;
                return false;
            }
            return true;
        }

        @Override
        public int read() throws IOException {
            if (eof) return -1;
            if (remaining == 0 && !nextChunk()) return -1;
            int b = in.read();
            if (b < 0) {
                eof = true;
                return -1;
            }
            remaining--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (eof) return -1;
            if (remaining == 0 && !nextChunk()) return -1;
            int toRead = Math.min(len, remaining);
            int r = in.read(b, off, toRead);
            if (r < 0) {
                eof = true;
                return -1;
            }
            remaining -= r;
            return r;
        }
    }
}
