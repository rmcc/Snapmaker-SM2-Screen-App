package fabscreen.libraries.legacy.server.http;

import android.content.Context;

import com.orhanobut.logger.Logger;
import com.yanzhenjie.andserver.framework.body.StringBody;
import com.yanzhenjie.andserver.http.HttpRequest;
import com.yanzhenjie.andserver.http.HttpResponse;
import com.yanzhenjie.andserver.util.StatusCode;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import fabscreen.libraries.legacy.BaseApplication;
import fabscreen.libraries.legacy.lib.LogHelper;
import fabscreen.libraries.legacy.view.FabFullScreenDialog;
import io.reactivex.android.schedulers.AndroidSchedulers;

public class OctoPrintAuthManager {
    private static final String KEYS_FILE_NAME = "octoprint_api_keys.json";
    private static final OctoPrintAuthManager INSTANCE = new OctoPrintAuthManager();

    public static final int APP_KEY_PENDING = 0;
    public static final int APP_KEY_APPROVED = 1;
    public static final int APP_KEY_DENIED = -1;

    public static OctoPrintAuthManager getInstance() {
        return INSTANCE;
    }

    private static class AppKeyEntry {
        final int state;
        final String apiKey;

        AppKeyEntry(int state, String apiKey) {
            this.state = state;
            this.apiKey = apiKey;
        }
    }

    private final Set<String> approvedKeys = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Map<String, AppKeyEntry> appKeyRequests = new ConcurrentHashMap<>();
    private final Map<String, String> activeSessions = new ConcurrentHashMap<>();
    private volatile boolean loaded = false;
    private volatile String activePromptId = null;
    private volatile FabFullScreenDialog activeDialog = null;

    private OctoPrintAuthManager() {
    }

    public static boolean ensureAuthorized(HttpRequest request, HttpResponse response) {
        String apiKey = extractApiKey(request);
        if (apiKey == null || apiKey.trim().isEmpty()) {
            response.setStatus(StatusCode.SC_FORBIDDEN);
            response.setBody(new StringBody("{\"error\":\"No API key provided\"}"));
            return false;
        }
        if (getInstance().authorize(apiKey.trim(), extractClientIp(request))) {
            return true;
        }
        response.setStatus(StatusCode.SC_FORBIDDEN);
        response.setBody(new StringBody("{\"error\":\"API key pending authorization on machine touchscreen.\"}"));
        return false;
    }

    public static boolean isRequestAuthorized(HttpRequest request) {
        String apiKey = extractApiKey(request);
        return apiKey != null && !apiKey.trim().isEmpty() && getInstance().isApproved(apiKey.trim());
    }

    public String createSessionForRequest(HttpRequest request) {
        String apiKey = extractApiKey(request);
        if (apiKey == null || !isApproved(apiKey.trim())) return null;
        String sessionToken = UUID.randomUUID().toString();
        activeSessions.put(sessionToken, apiKey.trim());
        return sessionToken;
    }

    public boolean isSessionValid(String sessionToken) {
        if (sessionToken == null || sessionToken.trim().isEmpty()) return false;
        String apiKey = activeSessions.get(sessionToken.trim());
        return apiKey != null && isApproved(apiKey);
    }

    public boolean isApproved(String apiKey) {
        if (apiKey == null || apiKey.trim().isEmpty()) return false;
        ensureLoaded();
        return approvedKeys.contains(apiKey.trim());
    }

    public boolean authorize(String apiKey, String clientIp) {
        if (apiKey == null || apiKey.trim().isEmpty()) return false;
        String trimmedKey = apiKey.trim();
        if (isApproved(trimmedKey)) return true;

        String label = formatClientLabel("An OctoPrint client", clientIp);
        showApprovalDialog(trimmedKey, label, () -> approveKey(trimmedKey), null);
        return false;
    }

    public String requestAppKey(String appName, HttpRequest request) {
        String appToken = UUID.randomUUID().toString();
        appKeyRequests.put(appToken, new AppKeyEntry(APP_KEY_PENDING, null));

        String cleanApp = (appName != null && !appName.trim().isEmpty()) ? appName.trim() : "An OctoPrint client";
        String label = formatClientLabel(cleanApp, extractClientIp(request));

        boolean shown = showApprovalDialog(appToken, label,
                () -> {
                    String generatedKey = UUID.randomUUID().toString().replace("-", "").toUpperCase();
                    approveKey(generatedKey);
                    appKeyRequests.put(appToken, new AppKeyEntry(APP_KEY_APPROVED, generatedKey));
                },
                () -> appKeyRequests.put(appToken, new AppKeyEntry(APP_KEY_DENIED, null)));

        if (!shown) {
            appKeyRequests.put(appToken, new AppKeyEntry(APP_KEY_DENIED, null));
        }
        return appToken;
    }

    public int getAppKeyDecisionState(String appToken) {
        AppKeyEntry entry = appKeyRequests.get(appToken);
        return entry != null ? entry.state : APP_KEY_DENIED;
    }

    public String consumeApprovedAppKey(String appToken) {
        AppKeyEntry entry = appKeyRequests.remove(appToken);
        return (entry != null && entry.state == APP_KEY_APPROVED) ? entry.apiKey : null;
    }
    private boolean showApprovalDialog(String promptId, String clientLabel, Runnable onApprove, Runnable onDeny) {
        synchronized (this) {
            if (activePromptId != null) {
                if (activeDialog != null && !activeDialog.isShowing()) {
                    activePromptId = null;
                    activeDialog = null;
                } else {
                    return false;
                }
            }
            activePromptId = promptId;
        }

        AndroidSchedulers.mainThread().scheduleDirect(() -> {
            try {
                Context context = BaseApplication.getInstance().getViewSub().getContext();
                if (context == null) {
                    if (onDeny != null) onDeny.run();
                    activePromptId = null;
                    return;
                }

                String pkg = context.getPackageName();
                int iconId = context.getResources().getIdentifier("pic_warning_remote_connect_120x120", "drawable", pkg);
                int titleId = context.getResources().getIdentifier("remote_connect_request", "string", pkg);
                int descId = context.getResources().getIdentifier("remote_connect_request_desc", "string", pkg);
                int yesId = context.getResources().getIdentifier("all_yes", "string", pkg);
                int noId = context.getResources().getIdentifier("all_no", "string", pkg);

                String fallback = clientLabel + " is trying to connect to this machine. Would you like to connect?";
                String message = descId != 0 ? context.getString(descId).replace("Snapmaker Luban", clientLabel) : fallback;

                FabFullScreenDialog dialog = FabFullScreenDialog.create(context);
                if (iconId != 0) dialog.setIcon(iconId);
                if (titleId != 0) dialog.setTitle(titleId);
                dialog.setMessage(message);

                dialog.setPositive(yesId != 0 ? yesId : android.R.string.yes, (v, which) -> {
                    v.dismiss();
                    if (onApprove != null) onApprove.run();
                    activeDialog = null;
                    activePromptId = null;
                    Logger.i("OctoPrint access approved for %s", clientLabel);
                });
                dialog.setNegative(noId != 0 ? noId : android.R.string.no, (v, which) -> {
                    v.dismiss();
                    if (onDeny != null) onDeny.run();
                    activeDialog = null;
                    activePromptId = null;
                    Logger.i("OctoPrint access denied for %s", clientLabel);
                });
                activeDialog = dialog;
                dialog.show();
            } catch (Throwable t) {
                LogHelper.log(t);
                if (onDeny != null) onDeny.run();
                activeDialog = null;
                activePromptId = null;
            }
        });
        return true;
    }

    private static String formatClientLabel(String name, String clientIp) {
        return name + (clientIp != null && !clientIp.isEmpty() ? " (" + clientIp + ")" : "");
    }

    public static String extractApiKey(HttpRequest request) {
        String key = request.getHeader("X-Api-Key");
        if (key == null || key.trim().isEmpty()) {
            String auth = request.getHeader("Authorization");
            if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
                key = auth.substring(7).trim();
            }
        }
        if (key == null || key.trim().isEmpty()) {
            key = request.getParameter("apikey");
        }
        return key;
    }

    private static String extractClientIp(HttpRequest request) {
        try {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.trim().isEmpty()) {
                int commaIdx = forwarded.indexOf(',');
                String ip = (commaIdx > 0 ? forwarded.substring(0, commaIdx) : forwarded).trim();
                return ip.startsWith("/") ? ip.substring(1) : ip;
            }
        } catch (Throwable ignored) {
        }
        return "unknown IP";
    }

    private synchronized void approveKey(String apiKey) {
        ensureLoaded();
        if (approvedKeys.add(apiKey)) saveKeys();
    }

    private synchronized void ensureLoaded() {
        if (loaded) return;
        loaded = true;
        File file = getStorageFile();
        if (file == null || !file.exists()) return;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) sb.append(line);
            if (sb.length() > 0) {
                JSONArray arr = new JSONObject(sb.toString()).optJSONArray("keys");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        String k = arr.optString(i, "").trim();
                        if (!k.isEmpty()) approvedKeys.add(k);
                    }
                }
            }
        } catch (Exception e) {
            LogHelper.log(e);
        }
    }

    private synchronized void saveKeys() {
        File file = getStorageFile();
        if (file == null) return;
        try {
            JSONArray arr = new JSONArray();
            for (String k : approvedKeys) arr.put(k);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(new JSONObject().put("keys", arr).toString().getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (Exception e) {
            LogHelper.log(e);
        }
    }

    private File getStorageFile() {
        try {
            File dir = BaseApplication.getInstance().getModel().getFilesDir();
            return dir != null ? new File(dir, KEYS_FILE_NAME) : null;
        } catch (Throwable t) {
            return null;
        }
    }
}
