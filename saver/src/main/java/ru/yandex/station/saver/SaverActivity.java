package ru.yandex.station.saver;

import android.app.Activity;
import android.graphics.Color;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.FrameLayout;

import java.io.BufferedReader;
import java.io.FileReader;

/** Лёгкая автономная заставка 4duk: страница в WebView + «пульс» Станции для рандомайзера. */
public class SaverActivity extends Activity {
    private WebView web;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setVerticalScrollBarEnabled(false);
        web.setHorizontalScrollBarEnabled(false);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setAllowFileAccess(true);
        s.setSupportZoom(false);
        s.setCacheMode(WebSettings.LOAD_NO_CACHE);
        web.addJavascriptInterface(new Pulse(), "Station");
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        web.loadUrl("file:///android_asset/life.html");
        hideBars();
    }

    private void hideBars() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideBars();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.onResume();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (web != null) web.onPause();
    }

    /** Ушли с экрана (запустился другой режим) — заставка полностью выгружается. */
    @Override
    protected void onStop() {
        super.onStop();
        finish();
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            web.removeJavascriptInterface("Station");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    private String firstLine(String path) {
        BufferedReader r = null;
        try {
            r = new BufferedReader(new FileReader(path), 256);
            return r.readLine();
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (r != null) r.close(); } catch (Throwable ignored) {}
        }
    }

    private class Pulse {
        @JavascriptInterface
        public boolean isAudioActive() {
            try {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                return am != null && am.isMusicActive();
            } catch (Throwable t) {
                return false;
            }
        }

        @JavascriptInterface
        public String pulse() {
            double temp = -1, load = -1, vol = -1;
            long mem = -1, rx = -1;
            try {
                String t = firstLine("/sys/class/thermal/thermal_zone0/temp");
                if (t != null) {
                    temp = Double.parseDouble(t.trim());
                    if (temp > 1000) temp /= 1000.0;
                }
            } catch (Throwable ignored) {}
            try {
                String l = firstLine("/proc/loadavg");
                if (l != null) load = Double.parseDouble(l.split(" ")[0]);
            } catch (Throwable ignored) {}
            BufferedReader r = null;
            try {
                r = new BufferedReader(new FileReader("/proc/meminfo"), 1024);
                long free = 0, cached = 0;
                String line;
                int n = 0;
                while ((line = r.readLine()) != null && n++ < 6) {
                    if (line.startsWith("MemFree:")) free = kb(line);
                    else if (line.startsWith("Cached:")) cached = kb(line);
                }
                mem = free + cached;
            } catch (Throwable ignored) {
            } finally {
                try { if (r != null) r.close(); } catch (Throwable ignored) {}
            }
            r = null;
            try {
                r = new BufferedReader(new FileReader("/proc/net/dev"), 1024);
                String line;
                long sum = 0;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (line.startsWith("wlan") || line.startsWith("eth")) {
                        String[] p = line.substring(line.indexOf(':') + 1).trim().split("\\s+");
                        sum += Long.parseLong(p[0]);
                    }
                }
                rx = sum;
            } catch (Throwable ignored) {
            } finally {
                try { if (r != null) r.close(); } catch (Throwable ignored) {}
            }
            try {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                if (max > 0) vol = am.getStreamVolume(AudioManager.STREAM_MUSIC) / (double) max;
            } catch (Throwable ignored) {}
            boolean active = isAudioActive();
            return "{\"t\":" + temp + ",\"l\":" + load + ",\"m\":" + mem + ",\"rx\":" + rx
                    + ",\"v\":" + vol + ",\"u\":" + (SystemClock.elapsedRealtime() / 1000)
                    + ",\"a\":" + (active ? "true" : "false") + "}";
        }

        private long kb(String line) {
            String[] p = line.split("\\s+");
            return Long.parseLong(p[1]);
        }
    }
}
