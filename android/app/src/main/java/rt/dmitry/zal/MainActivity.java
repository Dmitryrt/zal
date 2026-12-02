package rt.dmitry.zal;

import android.Manifest;
import android.app.AlarmManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.content.SharedPreferences;
import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.health.connect.client.PermissionController;
import androidx.webkit.WebViewAssetLoader;
import java.util.Set;
import org.json.JSONObject;

public class MainActivity extends ComponentActivity {
    private WebView webView;
    private boolean pageReady;
    private boolean backInFlight;
    private boolean garminReading;
    private boolean healthPromptDone;
    private boolean healthSetupOpened;
    private boolean exactAlarmAsked;
    private long lastHealthNote;
    private String pendingNotify;

    private final ActivityResultLauncher<Set<String>> healthPermission = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract(),
        granted -> HealthReader.pull(this)
    );

    private final ActivityResultLauncher<String> notifyPermission = registerForActivityResult(
        new ActivityResultContracts.RequestPermission(),
        granted -> {
            if (Boolean.TRUE.equals(granted) && pendingNotify != null) {
                NotifyScheduler.apply(this, pendingNotify);
                askExactAlarm(pendingNotify);
            } else if (!Boolean.TRUE.equals(granted)) {
                NotifyScheduler.apply(this, "{\"activity\":{\"on\":false},\"body\":{\"on\":false}}");
                if (webView != null) webView.evaluateJavascript("window.zalNotifyDenied && window.zalNotifyDenied()", null);
            }
            pendingNotify = null;
        }
    );

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);

        webView = new WebView(this);
        setContentView(webView);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        webView.clearCache(true);
        webView.addJavascriptInterface(new HealthBridge(), "ZalHealth");
        if (samsungHealth()) webView.addJavascriptInterface(new SamsungBridge(), "ZalSamsung");
        else webView.addJavascriptInterface(new GarminBridge(), "ZalGarmin");
        webView.addJavascriptInterface(new NotifyBridge(), "ZalNotifications");

        WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
            .build();

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return loader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
            }
        });
        webView.setBackgroundColor(Color.BLACK);
        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html?v=15");
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView == null || backInFlight) return;
                backInFlight = true;
                webView.evaluateJavascript(
                    "(function(){return !!(window.zalGoBack && window.zalGoBack());})()",
                    value -> {
                        backInFlight = false;
                        if (!"true".equals(value)) {
                            setEnabled(false);
                            getOnBackPressedDispatcher().onBackPressed();
                        }
                    }
                );
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!pageReady) return;
        if (samsungHealth()) HealthReader.pull(this);
        else pullGarminApi();
    }

    private boolean samsungHealth() {
        return getResources().getBoolean(R.bool.samsung_health);
    }

    private SharedPreferences garminPrefs() {
        return getSharedPreferences("zal-garmin", MODE_PRIVATE);
    }

    private String garminKey() {
        String key = garminPrefs().getString("apiKey", "");
        return key == null ? "" : key.trim();
    }

    public void pullGarminApi() {
        if (garminReading) return;
        String key = garminKey();
        if (key.isEmpty()) return;
        garminReading = true;
        new Thread(() -> {
            try {
                String json = GarminPull.fetch(key);
                deliverHealth(json);
            } catch (GarminPull.Failure error) {
                showHealthNote(error.getAuth()
                    ? "Garmin не принял ключ"
                    : "Не удалось обновить данные Garmin");
            } catch (Exception ignored) {
                showHealthNote("Не удалось обновить данные Garmin");
            } finally {
                garminReading = false;
            }
        }).start();
    }

    public boolean isHealthPromptDone() {
        return healthPromptDone;
    }

    public void markHealthPromptDone() {
        healthPromptDone = true;
    }

    public boolean isHealthSetupOpened() {
        return healthSetupOpened;
    }

    public void markHealthSetupOpened() {
        healthSetupOpened = true;
    }

    public void noteSamsungSyncOnce() {
        SharedPreferences prefs = getSharedPreferences("zal-samsung", MODE_PRIVATE);
        if (prefs.getBoolean("syncNoted", false)) return;
        prefs.edit().putBoolean("syncNoted", true).apply();
        showHealthNote("В Samsung Health включите синхронизацию с Health Connect");
    }

    public void openHealthConnect(boolean needsInstall) {
        runOnUiThread(() -> {
            try {
                if (needsInstall) {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.apps.healthdata&url=healthconnect%3A%2F%2Fonboarding")));
                    return;
                }
                Intent settings = new Intent("androidx.health.ACTION_HEALTH_CONNECT_SETTINGS");
                if (settings.resolveActivity(getPackageManager()) != null) {
                    startActivity(settings);
                    return;
                }
                Intent samsung = getPackageManager().getLaunchIntentForPackage("com.sec.android.app.shealth");
                if (samsung != null) startActivity(samsung);
            } catch (Exception ignored) {
                // The note already tells the user where to enable sync.
            }
        });
    }

    public void launchHealthPermission(Set<String> permissions) {
        healthPermission.launch(permissions);
    }

    public void deliverHealth(String json) {
        runOnUiThread(() -> {
            if (webView == null || json == null) return;
            webView.evaluateJavascript("window.applyZalHealth && window.applyZalHealth(" + json + ")", null);
        });
    }

    public void showHealthNote(String message) {
        long now = SystemClock.uptimeMillis();
        if (now - lastHealthNote < 8000) return;
        lastHealthNote = now;
        runOnUiThread(() -> {
            if (webView == null) return;
            webView.evaluateJavascript(
                "window.zalHealthNote && window.zalHealthNote(" + JSONObject.quote(message) + ")",
                null
            );
        });
    }

    public void saveNotifications(String json) {
        if (Build.VERSION.SDK_INT >= 33
            && NotifyScheduler.wantsOn(json)
            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pendingNotify = json;
            notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS);
            return;
        }
        NotifyScheduler.apply(this, json);
        askExactAlarm(json);
    }

    private void askExactAlarm(String json) {
        if (exactAlarmAsked || !NotifyScheduler.wantsOn(json) || Build.VERSION.SDK_INT < 31) return;
        AlarmManager alarms = (AlarmManager) getSystemService(ALARM_SERVICE);
        if (alarms == null || alarms.canScheduleExactAlarms()) return;
        exactAlarmAsked = true;
        showHealthNote("Чтобы напоминание приходило вовремя, разрешите точные будильники");
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + getPackageName())));
        } catch (Exception ignored) {
            // The reminder still uses a regular alarm.
        }
    }

    private final class HealthBridge {
        @JavascriptInterface
        public void pull() {
            runOnUiThread(() -> {
                if (samsungHealth()) HealthReader.pull(MainActivity.this);
                else pullGarminApi();
            });
        }
    }

    private final class SamsungBridge {
        @JavascriptInterface
        public boolean installed() {
            return true;
        }
    }

    private final class GarminBridge {
        @JavascriptInterface
        public boolean hasKey() {
            return !garminKey().isEmpty();
        }

        @JavascriptInterface
        public void save(String key) {
            String next = key == null ? "" : key.trim();
            if (next.length() > 200) next = next.substring(0, 200);
            garminPrefs().edit().putString("apiKey", next).apply();
            if (!next.isEmpty()) runOnUiThread(() -> pullGarminApi());
        }
    }

    private final class NotifyBridge {
        @JavascriptInterface
        public void save(String json) {
            runOnUiThread(() -> saveNotifications(json));
        }
    }
}
