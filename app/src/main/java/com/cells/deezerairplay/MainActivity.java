package com.cells.deezerairplay;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.cells.deezerairplay.core.RaopClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class MainActivity extends Activity implements AirPlayManager.StateListener {

    private static final String TAG = "DeezerAirPlay";
    private static final String HOME = "https://www.deezer.com/fr/";

    private final AirPlayManager airplay = AirPlayManager.get();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<DeviceDiscovery.Device> devices = new ArrayList<>();

    private SharedPreferences prefs;

    private DeviceDiscovery discovery;
    private WebView web;
    private Button deviceBtn, connectBtn;
    private TextView status;
    private CheckBox keepScreen;
    private String hookJs;
    private String workletJs;

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            refreshStatus();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        airplay.init(this);
        hookJs = readAsset("hook.js");
        workletJs = readAsset("capture-worklet.js");
        buildUi();
        setupWebView();
        discovery = new DeviceDiscovery(this, list -> {
            devices.clear();
            devices.addAll(list);
            Log.i(TAG, "devices: " + list);
        });
        discovery.start();
        airplay.addListener(this);
        updateButtons();
        if (state == null) web.loadUrl(startUrl());
        else web.restoreState(state);
    }

    // ------------------------------------------------------------------ UI

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Color.rgb(25, 25, 34));
        int p = dp(6);
        bar.setPadding(p, p, p, p);

        deviceBtn = new Button(this);
        deviceBtn.setAllCaps(false);
        deviceBtn.setOnClickListener(v -> chooseDevice());
        bar.addView(deviceBtn);

        connectBtn = new Button(this);
        connectBtn.setAllCaps(false);
        connectBtn.setOnClickListener(v -> toggleConnection());
        bar.addView(connectBtn);

        Button homeBtn = new Button(this);
        homeBtn.setAllCaps(false);
        homeBtn.setText("Lecteur");
        homeBtn.setOnClickListener(v -> web.loadUrl(startUrl()));
        bar.addView(homeBtn);

        Button reloadBtn = new Button(this);
        reloadBtn.setAllCaps(false);
        reloadBtn.setText("↻");
        reloadBtn.setOnClickListener(v -> web.reload());
        bar.addView(reloadBtn);

        TextView volLabel = new TextView(this);
        volLabel.setText("  Volume ampli");
        volLabel.setTextColor(Color.WHITE);
        bar.addView(volLabel);

        SeekBar vol = new SeekBar(this);
        vol.setMax(100);
        vol.setProgress((int) prefs.getFloat("volume", 50f));
        vol.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean fromUser) {
                if (!fromUser) return;
                prefs.edit().putFloat("volume", v).apply();
                airplay.setVolume(v);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        bar.addView(vol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        keepScreen = new CheckBox(this);
        keepScreen.setText("Écran allumé");
        keepScreen.setTextColor(Color.WHITE);
        keepScreen.setChecked(prefs.getBoolean("keepScreen", true));
        keepScreen.setOnCheckedChangeListener((b, on) -> {
            prefs.edit().putBoolean("keepScreen", on).apply();
            applyKeepScreen();
        });
        bar.addView(keepScreen);

        root.addView(bar);

        status = new TextView(this);
        status.setTextColor(Color.rgb(200, 200, 210));
        status.setBackgroundColor(Color.rgb(25, 25, 34));
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        status.setPadding(dp(10), 0, dp(10), dp(4));
        root.addView(status);

        web = new WebView(this);
        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
    }

    private void updateButtons() {
        String name = prefs.getString("name", null);
        deviceBtn.setText(name != null ? "Ampli : " + name : "Choisir l'ampli…");
        RaopClient.State s = airplay.getState();
        boolean busy = s == RaopClient.State.STREAMING || s == RaopClient.State.CONNECTING;
        connectBtn.setText(busy ? "Déconnecter" : "Connecter");
        applyKeepScreen();
        refreshStatus();
    }

    private void applyKeepScreen() {
        if (keepScreen.isChecked() && airplay.isStreaming()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void refreshStatus() {
        RaopClient.State s = airplay.getState();
        String text;
        switch (s) {
            case CONNECTING:
                text = airplay.getDetail() != null && airplay.getDetail().startsWith("recherche")
                        ? "Connexion : " + airplay.getDetail() + "…" : "Connexion à l'ampli…";
                break;
            case STREAMING:
                long now = System.currentTimeMillis();
                String audio;
                if (!airplay.isHooked()) audio = "lance un morceau dans Deezer";
                else if (now - airplay.getLastPcmMs() > 2000) audio = "pas de son reçu de Deezer";
                else if (now - airplay.getLastSoundMs() > 2000) audio = "silence (pause ?)";
                else audio = "musique envoyée ✓";
                text = "AirPlay connecté à " + airplay.getDeviceName() + " — " + audio
                        + " (environ 3 s de décalage, normal)";
                break;
            case ERROR:
                text = "Erreur : " + airplay.getDetail();
                break;
            default:
                text = "Non connecté — la musique joue sur la tablette.";
        }
        status.setText(text);
    }

    private void chooseDevice() {
        discovery.refresh();
        List<String> labels = new ArrayList<>();
        for (DeviceDiscovery.Device d : devices) labels.add(d.toString());
        labels.add("Saisir l'adresse IP…");
        new AlertDialog.Builder(this)
                .setTitle(devices.isEmpty() ? "Aucun ampli AirPlay détecté pour l'instant" : "Amplis AirPlay détectés")
                .setItems(labels.toArray(new String[0]), (dlg, which) -> {
                    if (which < devices.size()) saveDevice(devices.get(which));
                    else askManualAddress();
                })
                .show();
    }

    private void askManualAddress() {
        EditText input = new EditText(this);
        input.setHint("192.168.1.50 ou 192.168.1.50:49152");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setText(prefs.getString("host", ""));
        new AlertDialog.Builder(this)
                .setTitle("Adresse IP de l'ampli")
                .setMessage("Le port AirPlay est trouvé automatiquement. Tu peux aussi le préciser après « : ».")
                .setView(input)
                .setPositiveButton("OK", (d, w) -> {
                    String t = input.getText().toString().trim();
                    if (t.isEmpty()) return;
                    String host = t;
                    int port = t.equals(prefs.getString("host", "")) ? prefs.getInt("port", 5000) : 5000;
                    int c = t.lastIndexOf(':');
                    if (c > 0) {
                        host = t.substring(0, c);
                        try { port = Integer.parseInt(t.substring(c + 1)); } catch (NumberFormatException ignored) { }
                    }
                    saveDevice(new DeviceDiscovery.Device(host, host, port, false));
                })
                .setNegativeButton("Annuler", null)
                .show();
    }

    private void saveDevice(DeviceDiscovery.Device d) {
        prefs.edit().putString("name", d.name).putString("host", d.host).putInt("port", d.port)
                .putBoolean("enc", d.requireEncryption).apply();
        updateButtons();
    }

    private DeviceDiscovery.Device savedDevice() {
        String host = prefs.getString("host", null);
        if (host == null) return null;
        // refresh port/IP from live discovery when the same receiver is visible
        String name = prefs.getString("name", host);
        for (DeviceDiscovery.Device d : devices) if (d.name.equals(name)) { saveDevice(d); return d; }
        return new DeviceDiscovery.Device(name, host, prefs.getInt("port", 5000), prefs.getBoolean("enc", false));
    }

    private void toggleConnection() {
        RaopClient.State s = airplay.getState();
        if (s == RaopClient.State.STREAMING || s == RaopClient.State.CONNECTING) {
            airplay.disconnect();
            return;
        }
        DeviceDiscovery.Device d = savedDevice();
        if (d == null) {
            chooseDevice();
            return;
        }
        airplay.connect(d, prefs.getFloat("volume", 50f));
    }

    @Override
    public void onState(RaopClient.State s, String detail) {
        if (s == RaopClient.State.STREAMING) StreamService.start(this, airplay.getDeviceName());
        else if (s != RaopClient.State.CONNECTING) StreamService.stop(this);
        if (s == RaopClient.State.ERROR) Toast.makeText(this, "AirPlay : " + detail, Toast.LENGTH_LONG).show();
        updateButtons();
    }

    @Override
    public void onDeviceResolved(DeviceDiscovery.Device d) {
        saveDevice(d);
    }

    // ------------------------------------------------------------------ WebView

    private void setupWebView() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        String ua = desktopUserAgent(s.getUserAgentString());
        s.setUserAgentString(ua);
        // Client hints (Sec-CH-UA-Platform/Mobile headers) would still say "Android, mobile"
        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            Matcher m = Pattern.compile("Chrome/(\\d+)").matcher(ua);
            String major = m.find() ? m.group(1) : "120";
            java.util.List<androidx.webkit.UserAgentMetadata.BrandVersion> brands = new java.util.ArrayList<>();
            brands.add(new androidx.webkit.UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Chromium").setMajorVersion(major).setFullVersion(major + ".0.0.0").build());
            brands.add(new androidx.webkit.UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Google Chrome").setMajorVersion(major).setFullVersion(major + ".0.0.0").build());
            brands.add(new androidx.webkit.UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Not=A?Brand").setMajorVersion("99").setFullVersion("99.0.0.0").build());
            androidx.webkit.WebSettingsCompat.setUserAgentMetadata(s, new androidx.webkit.UserAgentMetadata.Builder()
                    .setBrandVersionList(brands)
                    .setFullVersion(major + ".0.0.0")
                    .setPlatform("Windows")
                    .setPlatformVersion("15.0.0")
                    .setArchitecture("x86")
                    .setBitness(64)
                    .setMobile(false)
                    .setModel("")
                    .setWow64(false)
                    .build());
            Log.i(TAG, "client hints: Windows desktop");
        } else {
            Log.i(TAG, "client hints: non modifiables sur ce WebView");
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            androidx.webkit.WebSettingsCompat.setRequestedWithHeaderOriginAllowList(s, Collections.<String>emptySet());
        }
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);

        web.addJavascriptInterface(new Bridge(), "DzAirPlay");
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(web, hookJs, Collections.singleton("*"));
        }
        // Serve the capture worklet from Deezer's own origin so its security policy accepts it
        if (android.os.Build.VERSION.SDK_INT >= 24) {
            android.webkit.ServiceWorkerController.getInstance().setServiceWorkerClient(
                    new android.webkit.ServiceWorkerClient() {
                        @Override
                        public android.webkit.WebResourceResponse shouldInterceptRequest(android.webkit.WebResourceRequest r) {
                            return workletResponse(r.getUrl());
                        }
                    });
        }
        web.setWebViewClient(new WebViewClient() {
            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView v, android.webkit.WebResourceRequest r) {
                return workletResponse(r.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, android.webkit.WebResourceRequest r) {
                String url = r.getUrl().toString();
                if (r.isForMainFrame() && isOffersPage(url) && hasDeezerSession() && offersBlocked < 3) {
                    offersBlocked++;
                    String target = startUrl();
                    Log.i(TAG, "navigation vers les offres bloquée -> " + stripQuery(target));
                    if (!isOffersPage(target)) v.loadUrl(target);
                    return true;
                }
                return false;
            }

            @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap icon) {
                Log.i(TAG, "page: " + stripQuery(url) + " | session Deezer : " + (hasDeezerSession() ? "oui" : "non"));
                // Deezer's home sends a signed-in tablet to its offers page: go back to the player instead
                if (isOffersPage(url) && hasDeezerSession() && !offersRedirectDone) {
                    offersRedirectDone = true;
                    String target = startUrl();
                    if (!isOffersPage(target)) {
                        Log.i(TAG, "offres -> lecteur : " + stripQuery(target));
                        v.stopLoading();
                        v.loadUrl(target);
                    }
                }
            }

            @Override public void doUpdateVisitedHistory(WebView v, String url, boolean reload) {
                if (isPlayerPage(url)) prefs.edit().putString("lastPlayerUrl", stripQuery(url)).apply();
            }

            @Override public void onPageFinished(WebView v, String url) {
                v.evaluateJavascript(hookJs, null);   // fallback for older WebViews (no-op if already injected)
                CookieManager.getInstance().flush();
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(ConsoleMessage m) {
                Log.d(TAG, "console: " + m.message());
                return true;
            }
        });
    }

    private boolean offersRedirectDone;
    private int offersBlocked;

    /** Last Deezer player page visited (SPA navigation included), else the generic entry point. */
    private String startUrl() {
        String last = prefs.getString("lastPlayerUrl", null);
        if (last != null) last = stripQuery(last);
        if (last != null && !isPlayerPage(last)) last = null;
        return last != null ? last : HOME;
    }

    /** Drops "?..." and "#...": Deezer may put the login token (arl) there. */
    private static String stripQuery(String url) {
        if (url == null) return null;
        int q = url.indexOf('?');
        int h = url.indexOf('#');
        int cut = q < 0 ? h : (h < 0 ? q : Math.min(q, h));
        return cut < 0 ? url : url.substring(0, cut);
    }

    private static boolean isOffersPage(String url) {
        return url != null && url.contains("deezer.com") && (url.contains("/offers") || url.contains("/offres"));
    }

    private static boolean isPlayerPage(String url) {
        if (url == null || !url.startsWith("https://www.deezer.com/")) return false;
        String[] excluded = {"/offers", "/offres", "/login", "/register", "/signup", "/account", "/payment",
                "/legal", "/company", "/features", "/download", "/__dzap/", "/channels/"};
        for (String e : excluded) if (url.contains(e)) return false;
        String path = android.net.Uri.parse(url).getPath();
        return path != null && path.length() > 4;   // more than just "/fr/"
    }

    /** True when Deezer's login cookie is present (its value is never logged). */
    private static boolean hasDeezerSession() {
        String c = CookieManager.getInstance().getCookie("https://www.deezer.com");
        return c != null && (c.contains("arl=") || c.contains("sid="));
    }

    private android.webkit.WebResourceResponse workletResponse(android.net.Uri url) {
        if (url == null || url.getPath() == null || !url.getPath().endsWith("/__dzap/capture-worklet.js")) return null;
        java.util.Map<String, String> headers = new java.util.HashMap<>();
        headers.put("Cache-Control", "no-store");
        headers.put("Access-Control-Allow-Origin", "*");
        return new android.webkit.WebResourceResponse("application/javascript", "utf-8", 200, "OK", headers,
                new java.io.ByteArrayInputStream(workletJs.getBytes(StandardCharsets.UTF_8)));
    }

    /** Deezer only serves its web player to desktop browsers. */
    private static String desktopUserAgent(String webViewUa) {
        String chrome = "120.0.0.0";
        Matcher m = Pattern.compile("Chrome/([0-9.]+)").matcher(webViewUa);
        if (m.find()) chrome = m.group(1);
        return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/"
                + chrome + " Safari/537.36";
    }

    private final class Bridge {
        @JavascriptInterface public void pcm(String b64, int rate) { airplay.pushBase64(b64, rate); }
        @JavascriptInterface public boolean active() { return airplay.isStreaming(); }
        @JavascriptInterface public void hooked() { airplay.setHooked(); }
        @JavascriptInterface public void log(String msg) { Log.i(TAG, "js: " + msg); }
        @JavascriptInterface public String workletSource() { return workletJs; }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onBackPressed() {
        if (web.canGoBack()) web.goBack();
        else moveTaskToBack(true);   // keep the music going
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(ticker);
        updateButtons();
    }

    @Override
    protected void onPause() {
        // The WebView is deliberately NOT paused: Deezer must keep playing in the background.
        handler.removeCallbacks(ticker);
        CookieManager.getInstance().flush();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        airplay.removeListener(this);
        discovery.stop();
        if (isFinishing()) {
            airplay.disconnect();
            StreamService.stop(this);
        }
        web.destroy();
        super.onDestroy();
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
