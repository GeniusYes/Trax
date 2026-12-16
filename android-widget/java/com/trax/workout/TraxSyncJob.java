package com.trax.workout;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Фоновая отправка отметок из виджета в trax_data.json (скрытая папка приложения на Google Диске).
 * Токен берётся так же, как в плагине входа, через аккаунт, которым вошли в Trax: без окон и без открытия приложения.
 * Если сети нет, Android сам запустит задачу, когда сеть появится.
 */
public class TraxSyncJob extends JobService {
    private static final String TAG = "TraxWidget";
    private static final int JOB_ID = 7301;
    // Та же строка разрешений, что у плагина входа (см. build-apk.yml), чтобы токен выдавался без запроса.
    private static final String SCOPE = "oauth2:profile email https://www.googleapis.com/auth/drive.file https://www.googleapis.com/auth/drive.appdata";
    private static final String FILE_NAME = "trax_data.json";

    static void schedule(Context ctx) {
        JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(ctx, TraxSyncJob.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .build();
        js.schedule(job);
    }

    @Override
    public boolean onStartJob(final JobParameters params) {
        new Thread(() -> {
            boolean retry = false;
            try {
                retry = run(getApplicationContext());
            } catch (Exception e) {
                Log.w(TAG, "sync failed", e);
                retry = true;
            }
            TraxWidget.refreshAll(getApplicationContext());
            jobFinished(params, retry);
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }

    // Отправки идут строго по одной: иначе «Отменить» могло прочитать Диск
    // раньше, чем предыдущая отправка записала туда отметку.
    private static final Object LOCK = new Object();

    /** @return true, если стоит повторить позже (временная ошибка сети). */
    static boolean run(Context ctx) throws Exception {
        synchronized (LOCK) {
            return runLocked(ctx);
        }
    }

    private static boolean runLocked(Context ctx) throws Exception {
        JSONArray ops = TraxWidgetStore.getOps(ctx);
        if (ops.length() == 0) return false;
        String email = TraxWidgetStore.email(ctx);
        if (email.isEmpty()) {
            TraxWidgetStore.setStatus(ctx, TraxWidgetStore.STATUS_NEEDS_APP);
            return false;
        }
        Account account = new Account(email, "com.google");
        String token = token(ctx, account);
        if (token == null) {
            TraxWidgetStore.setStatus(ctx, TraxWidgetStore.STATUS_NEEDS_APP);
            return false;
        }
        try {
            return sync(ctx, token, ops);
        } catch (AuthError e) {
            AccountManager.get(ctx).invalidateAuthToken("com.google", token);
            token = token(ctx, account);
            if (token == null) {
                TraxWidgetStore.setStatus(ctx, TraxWidgetStore.STATUS_NEEDS_APP);
                return false;
            }
            try {
                return sync(ctx, token, ops);
            } catch (AuthError e2) {
                TraxWidgetStore.setStatus(ctx, TraxWidgetStore.STATUS_NEEDS_APP);
                return false;
            }
        }
    }

    private static String token(Context ctx, Account account) {
        try {
            Bundle b = AccountManager.get(ctx).getAuthToken(account, SCOPE, null, false, null, null).getResult();
            return b == null ? null : b.getString(AccountManager.KEY_AUTHTOKEN);
        } catch (Exception e) {
            Log.w(TAG, "no token", e);
            return null;
        }
    }

    private static boolean sync(Context ctx, String token, JSONArray ops) throws Exception {
        String q = URLEncoder.encode("name='" + FILE_NAME + "' and trashed=false", "UTF-8");
        JSONObject list = new JSONObject(http("GET",
            "https://www.googleapis.com/drive/v3/files?spaces=appDataFolder&fields=files(id)&q=" + q, token, null));
        JSONArray files = list.optJSONArray("files");
        if (files == null || files.length() == 0) {
            // Данных на Диске ещё нет: отметку перенесёт приложение при открытии.
            TraxWidgetStore.setStatus(ctx, TraxWidgetStore.STATUS_NEEDS_APP);
            return false;
        }
        String fileId = files.getJSONObject(0).getString("id");
        JSONObject root = new JSONObject(http("GET",
            "https://www.googleapis.com/drive/v3/files/" + fileId + "?alt=media", token, null));
        JSONObject payload = root.getJSONObject("payload");
        JSONObject current = payload.getJSONObject("current");
        JSONArray history = payload.optJSONArray("history");
        JSONArray workouts = current.optJSONArray("workouts");
        if (workouts == null) {
            workouts = new JSONArray();
            current.put("workouts", workouts);
        }
        int total = current.optInt("total", 10);

        Set<String> applied = new HashSet<>();
        boolean changed = false;
        for (int i = 0; i < ops.length(); i++) {
            JSONObject op = ops.getJSONObject(i);
            String id = op.optString("id");
            applied.add(TraxWidgetStore.key(op));
            if ("add".equals(op.optString("t"))) {
                if (hasWorkout(current, history, id)) continue;
                if (workouts.length() >= total) continue; // абонемент уже заполнен
                JSONObject w = new JSONObject();
                w.put("id", id);
                w.put("date", op.optString("date"));
                w.put("comment", "");
                workouts.put(w);
                changed = true;
            } else if ("del".equals(op.optString("t"))) {
                if (removeWorkout(workouts, id)) changed = true;
                if (history != null) {
                    for (int c = 0; c < history.length(); c++) {
                        JSONObject cyc = history.optJSONObject(c);
                        if (cyc != null && cyc.optJSONArray("workouts") != null
                            && removeWorkout(cyc.optJSONArray("workouts"), id)) changed = true;
                    }
                }
            }
        }

        if (changed) {
            current.put("workouts", sortByDate(workouts));
            workouts = current.getJSONArray("workouts");
            root.put("updatedAt", System.currentTimeMillis());
            http("POST", "https://www.googleapis.com/upload/drive/v3/files/" + fileId + "?uploadType=media",
                token, root.toString());
        }

        TraxWidgetStore.ack(ctx, applied);
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < workouts.length(); i++) {
            JSONObject w = workouts.optJSONObject(i);
            if (w != null) ids.add(w.optString("id"));
        }
        TraxWidgetStore.setSummary(ctx, workouts.length(), total, null, ids);
        return false;
    }

    private static boolean hasWorkout(JSONObject current, JSONArray history, String id) {
        if (indexOf(current.optJSONArray("workouts"), id) >= 0) return true;
        if (history == null) return false;
        for (int c = 0; c < history.length(); c++) {
            JSONObject cyc = history.optJSONObject(c);
            if (cyc != null && indexOf(cyc.optJSONArray("workouts"), id) >= 0) return true;
        }
        return false;
    }

    private static int indexOf(JSONArray arr, String id) {
        if (arr == null) return -1;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject w = arr.optJSONObject(i);
            if (w != null && id.equals(w.optString("id"))) return i;
        }
        return -1;
    }

    private static boolean removeWorkout(JSONArray arr, String id) {
        int i = indexOf(arr, id);
        if (i < 0) return false;
        arr.remove(i);
        return true;
    }

    // Даты хранятся как toISOString() (UTC), поэтому их можно сравнивать как строки.
    private static JSONArray sortByDate(JSONArray arr) {
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject w = arr.optJSONObject(i);
            if (w != null) list.add(w);
        }
        Collections.sort(list, (a, b) -> a.optString("date").compareTo(b.optString("date")));
        JSONArray out = new JSONArray();
        for (JSONObject w : list) out.put(w);
        return out;
    }

    static class AuthError extends IOException {
        AuthError(String m) { super(m); }
    }

    private static String http(String method, String url, String token, String body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15_000);
        c.setReadTimeout(20_000);
        c.setRequestMethod(method);
        c.setRequestProperty("Authorization", "Bearer " + token);
        if (body != null) {
            // HttpURLConnection не умеет PATCH, Google API понимает подмену метода.
            c.setRequestProperty("X-HTTP-Method-Override", "PATCH");
            c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            c.setDoOutput(true);
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String text = read(is);
        c.disconnect();
        if (code == 401 || code == 403) throw new AuthError(code + " " + text);
        if (code >= 400) throw new IOException(code + " " + text);
        return text;
    }

    private static String read(InputStream is) throws IOException {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        return bos.toString("UTF-8");
    }
}
