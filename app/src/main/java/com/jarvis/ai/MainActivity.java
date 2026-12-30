package com.jarvis.ai;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Locale;

public class MainActivity extends Activity {

    private WebView web;
    private SpeechRecognizer sr;
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private boolean wantListen = false;
    private boolean sessionActive = false;
    private final Handler h = new Handler(Looper.getMainLooper());
    private static final int REQ_PERM = 11;
    private static final int REQ_IMG = 22;

    private final Runnable retry = new Runnable() {
        public void run() { if (wantListen && !sessionActive) startRec(); }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Color.parseColor("#05070d"));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#05070d"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setDatabaseEnabled(true);
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");

        initTts();
        ensureRecognizer();
        createChannel();
        askMicIfNeeded();
    }

    private boolean hasMic() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void askMicIfNeeded() {
        if (hasMic()) return;
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}, REQ_PERM);
        } else {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERM);
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_PERM) {
            if (hasMic()) {
                if (wantListen) {
                    sessionActive = false;
                    h.removeCallbacks(retry);
                    h.postDelayed(retry, 300);
                }
            } else {
                wantListen = false;
                js("window.onSpeechError && onSpeechError('Mic permission chahiye. Phone settings se allow karo.')");
            }
        }
    }

    private void js(final String code) {
        runOnUiThread(new Runnable() {
            public void run() {
                try { web.evaluateJavascript(code, null); } catch (Exception e) {}
            }
        });
    }

    private void initTts() {
        tts = new TextToSpeech(this, new TextToSpeech.OnInitListener() {
            public void onInit(int status) {
                if (status == TextToSpeech.SUCCESS) {
                    try {
                        int r = tts.setLanguage(new Locale("en", "IN"));
                        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                            tts.setLanguage(Locale.US);
                        }
                        tts.setSpeechRate(0.98f);
                    } catch (Exception e) {}
                    tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        public void onStart(String id) { js("window.onSpeaking && onSpeaking(true)"); }
                        public void onDone(String id) { js("window.onSpeaking && onSpeaking(false)"); js("window.onTtsDone && onTtsDone()"); }
                        public void onError(String id) { js("window.onSpeaking && onSpeaking(false)"); js("window.onTtsDone && onTtsDone()"); }
                    });
                    ttsReady = true;
                }
            }
        });
    }

    private void ensureRecognizer() {
        if (sr != null) return;
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return;
        sr = SpeechRecognizer.createSpeechRecognizer(this);
        sr.setRecognitionListener(new RecognitionListener() {
            public void onReadyForSpeech(Bundle p) {
                js("window.onSpeechError && onSpeechError('')");
            }
            public void onBeginningOfSpeech() {}
            public void onRmsChanged(float r) {}
            public void onBufferReceived(byte[] b) {}
            public void onEndOfSpeech() {}
            public void onError(int e) {
                sessionActive = false;
                if (!wantListen) return;
                if (e == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    wantListen = false;
                    js("window.onSpeechError && onSpeechError('Mic permission nahi mila')");
                    return;
                }
                if (e == SpeechRecognizer.ERROR_CLIENT || e == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                    resetRecognizer();
                    h.removeCallbacks(retry);
                    h.postDelayed(retry, 1200);
                    return;
                }
                if (e == SpeechRecognizer.ERROR_AUDIO) {
                    js("window.onSpeechError && onSpeechError('Mic audio error, phir try karo')");
                }
                h.removeCallbacks(retry);
                h.postDelayed(retry, 600);
            }
            public void onResults(Bundle r) {
                sessionActive = false;
                ArrayList<String> list = r.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                String t = (list != null && list.size() > 0) ? list.get(0) : "";
                if (t != null && t.length() > 0) js("window.onSpeech && onSpeech(" + JSONObject.quote(t) + ")");
                if (wantListen) {
                    h.removeCallbacks(retry);
                    h.postDelayed(retry, 350);
                }
            }
            public void onPartialResults(Bundle b) {}
            public void onEvent(int e, Bundle b) {}
        });
    }

    private void resetRecognizer() {
        sessionActive = false;
        if (sr != null) {
            try { sr.cancel(); } catch (Exception e) {}
            try { sr.destroy(); } catch (Exception e) {}
            sr = null;
        }
        ensureRecognizer();
    }

    private void startRec() {
        if (!wantListen || sessionActive) return;
        if (!hasMic()) {
            askMicIfNeeded();
            return;
        }
        ensureRecognizer();
        if (sr == null) {
            wantListen = false;
            js("window.onSpeechError && onSpeechError('Phone me speech service nahi mili. Google app install/update karo.')");
            return;
        }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN");
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "en-IN");
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L);
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L);
        sessionActive = true;
        try { sr.startListening(i); }
        catch (Exception e) {
            sessionActive = false;
            h.removeCallbacks(retry);
            h.postDelayed(retry, 1000);
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel("jarvis", "JARVIS", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("JARVIS replies");
            nm.createNotificationChannel(ch);
        }
    }

    private String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line).append('\n');
        br.close();
        return sb.toString();
    }

    private class Bridge {
        @JavascriptInterface
        public void speak(final String text) {
            if (text == null || text.trim().length() == 0 || !ttsReady) return;
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis");
        }

        @JavascriptInterface
        public void stopSpeak() {
            if (ttsReady) tts.stop();
            js("window.onSpeaking && onSpeaking(false)");
            js("window.onTtsDone && onTtsDone()");
        }

        @JavascriptInterface
        public void startListening() {
            runOnUiThread(new Runnable() {
                public void run() {
                    wantListen = true;
                    if (!hasMic()) {
                        askMicIfNeeded();
                        return;
                    }
                    ensureRecognizer();
                    if (sr == null) {
                        wantListen = false;
                        js("window.onSpeechError && onSpeechError('Phone me speech service nahi mili. Google app install/update karo.')");
                        return;
                    }
                    sessionActive = false;
                    h.removeCallbacks(retry);
                    try { sr.cancel(); } catch (Exception e) {}
                    h.postDelayed(retry, 300);
                }
            });
        }

        @JavascriptInterface
        public void stopListening() {
            runOnUiThread(new Runnable() {
                public void run() {
                    wantListen = false;
                    sessionActive = false;
                    h.removeCallbacks(retry);
                    if (sr != null) { try { sr.cancel(); } catch (Exception e) {} }
                }
            });
        }

        @JavascriptInterface
        public void openApp(final String name) {
            runOnUiThread(new Runnable() {
                public void run() {
                    String n = name.toLowerCase();
                    String pkg = null;
                    if (n.contains("youtube")) pkg = "com.google.android.youtube";
                    else if (n.contains("chrome")) pkg = "com.android.chrome";
                    else if (n.contains("browser")) pkg = "com.android.chrome";
                    else if (n.contains("whatsapp")) pkg = "com.whatsapp";
                    else if (n.contains("instagram")) pkg = "com.instagram.android";
                    else if (n.contains("facebook")) pkg = "com.facebook.katana";
                    else if (n.contains("gmail") || n.contains("mail")) pkg = "com.google.android.gm";
                    else if (n.contains("map")) pkg = "com.google.android.apps.maps";
                    else if (n.contains("camera")) pkg = "com.android.camera";
                    else if (n.contains("setting")) pkg = "com.android.settings";
                    else if (n.contains("play store") || n.contains("playstore")) pkg = "com.android.vending";
                    else if (n.contains("spotify")) pkg = "com.spotify.music";
                    else if (n.contains("telegram")) pkg = "org.telegram.messenger";
                    boolean ok = false;
                    if (pkg != null) {
                        Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
                        if (i != null) {
                            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(i);
                            ok = true;
                        }
                    }
                    js("window.onAppResult && onAppResult(" + JSONObject.quote(name) + "," + (ok ? "true" : "false") + ")");
                }
            });
        }

        @JavascriptInterface
        public void openUrl(final String url) {
            runOnUiThread(new Runnable() {
                public void run() {
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                    } catch (Exception e) {}
                }
            });
        }

        @JavascriptInterface
        public void notifyMe(final String title, final String body) {
            try {
                createChannel();
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                Notification.Builder nb = (Build.VERSION.SDK_INT >= 26)
                        ? new Notification.Builder(MainActivity.this, "jarvis")
                        : new Notification.Builder(MainActivity.this);
                nb.setContentTitle(title)
                  .setContentText(body)
                  .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                  .setAutoCancel(true);
                Intent i = new Intent(MainActivity.this, MainActivity.class);
                i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
                nb.setContentIntent(android.app.PendingIntent.getActivity(MainActivity.this, 0, i, android.app.PendingIntent.FLAG_UPDATE_CURRENT));
                nm.notify(1001, nb.build());
            } catch (Exception e) {}
        }

        @JavascriptInterface
        public String getInfo() {
            JSONObject o = new JSONObject();
            try {
                BatteryManager bm = (BatteryManager) getSystemService(Context.BATTERY_SERVICE);
                int lvl = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                o.put("battery", lvl + "%");
                o.put("model", Build.MANUFACTURER + " " + Build.MODEL);
                o.put("android", Build.VERSION.RELEASE);
                DisplayMetrics dm = getResources().getDisplayMetrics();
                o.put("screen", dm.widthPixels + "x" + dm.heightPixels);
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                NetworkInfo ni = cm.getActiveNetworkInfo();
                o.put("network", (ni != null && ni.isConnected()) ? "connected" : "offline");
                o.put("time", new java.util.Date().toString());
            } catch (Exception e) {}
            return o.toString();
        }

        @JavascriptInterface
        public void copyText(final String text) {
            runOnUiThread(new Runnable() {
                public void run() {
                    android.content.ClipboardManager c = (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    c.setPrimaryClip(android.content.ClipData.newPlainText("jarvis", text));
                    js("window.onCopied && onCopied()");
                }
            });
        }

        @JavascriptInterface
        public void pickImage() {
            runOnUiThread(new Runnable() {
                public void run() {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.setType("image/*");
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    try {
                        startActivityForResult(Intent.createChooser(i, "Photo chuno"), REQ_IMG);
                    } catch (Exception e) {
                        js("window.onImageError && onImageError('Gallery nahi khuli')");
                    }
                }
            });
        }

        @JavascriptInterface
        public void askGemini(final String key, final String model, final String body, final String reqId) {
            new Thread(new Runnable() {
                public void run() {
                    String result = "";
                    boolean ok = false;
                    HttpURLConnection c = null;
                    try {
                        URL u = new URL("https://generativelanguage.googleapis.com/v1beta/models/" + model + ":generateContent?key=" + key);
                        c = (HttpURLConnection) u.openConnection();
                        c.setRequestMethod("POST");
                        c.setConnectTimeout(20000);
                        c.setReadTimeout(60000);
                        c.setDoOutput(true);
                        c.setRequestProperty("Content-Type", "application/json");
                        OutputStream os = c.getOutputStream();
                        os.write(body.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        os.close();
                        int code = c.getResponseCode();
                        InputStream is = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
                        result = readAll(is);
                        ok = (code >= 200 && code < 300);
                    } catch (Exception e) {
                        result = "{\"error\":{\"message\":\"" + String.valueOf(e.getMessage()).replace("\"", "'") + "\"}}";
                    } finally {
                        if (c != null) c.disconnect();
                    }
                    final String fr = result;
                    final boolean fo = ok;
                    js("window.onGemini && onGemini(" + JSONObject.quote(reqId) + "," + (fo ? "true" : "false") + "," + JSONObject.quote(fr) + ")");
                }
            }).start();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_IMG && res == RESULT_OK && data != null && data.getData() != null) {
            try {
                Uri uri = data.getData();
                String mime = getContentResolver().getType(uri);
                if (mime == null) mime = "image/jpeg";
                InputStream is = getContentResolver().openInputStream(uri);
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                int total = 0;
                while ((n = is.read(buf)) > 0) {
                    total += n;
                    if (total > 6000000) break;
                    bo.write(buf, 0, n);
                }
                is.close();
                String b64 = Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
                js("window.onImage && onImage(" + JSONObject.quote(mime) + "," + JSONObject.quote(b64) + ")");
            } catch (Exception e) {
                js("window.onImageError && onImageError('Photo padh nahi paya')");
            }
        }
    }

    @Override
    protected void onDestroy() {
        wantListen = false;
        h.removeCallbacks(retry);
        try { if (tts != null) { tts.stop(); tts.shutdown(); } } catch (Exception e) {}
        try { if (sr != null) sr.destroy(); } catch (Exception e) {}
        try { if (web != null) web.destroy(); } catch (Exception e) {}
        super.onDestroy();
    }
}
