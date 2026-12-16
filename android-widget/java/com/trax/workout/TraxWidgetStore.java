package com.trax.workout;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;

/**
 * Состояние виджета и очередь отметок, которые ещё не попали на Google Диск.
 * Отметка = операция {t: "add"|"del", id, date}. Операции идемпотентны по id:
 * их могут применить и фоновая задача (TraxSyncJob), и само приложение, дубля не будет.
 */
final class TraxWidgetStore {
    private static final String PREFS = "trax_widget";

    static final int STATUS_NONE = 0;
    static final int STATUS_SENDING = 1;
    static final int STATUS_SAVED = 2;
    static final int STATUS_NEEDS_APP = 3;

    private TraxWidgetStore() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String isoNow(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(ms));
    }

    static synchronized JSONArray getOps(Context ctx) {
        try {
            return new JSONArray(prefs(ctx).getString("ops", "[]"));
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    private static void putOps(Context ctx, JSONArray ops) {
        prefs(ctx).edit().putString("ops", ops.toString()).apply();
    }

    static String key(JSONObject op) {
        return op.optString("t") + ":" + op.optString("id");
    }

    /** Тап «Тренировка прошла»: запомнить отметку и показать её в виджете. */
    static synchronized void addMark(Context ctx) {
        long now = System.currentTimeMillis();
        String id = "w_" + now;
        JSONArray ops = getOps(ctx);
        try {
            JSONObject op = new JSONObject();
            op.put("t", "add");
            op.put("id", id);
            op.put("date", isoNow(now));
            ops.put(op);
        } catch (JSONException ignored) {}
        putOps(ctx, ops);
        SharedPreferences p = prefs(ctx);
        p.edit()
            .putString("lastId", id)
            .putLong("lastTs", now)
            .putInt("done", p.getInt("done", 0) + 1)
            .putInt("status", STATUS_SENDING)
            .apply();
    }

    /** «Отменить»: убрать последнюю отметку из очереди или поставить удаление с Диска. */
    static synchronized void undoMark(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String id = p.getString("lastId", "");
        if (id.isEmpty()) return;
        JSONArray ops = getOps(ctx);
        JSONArray kept = new JSONArray();
        for (int i = 0; i < ops.length(); i++) {
            JSONObject op = ops.optJSONObject(i);
            if (op == null) continue;
            if ("add".equals(op.optString("t")) && id.equals(op.optString("id"))) {
                continue;
            }
            kept.put(op);
        }
        // Удаление ставим всегда: фоновая отправка могла уже забрать эту отметку
        // и как раз сейчас записывает её на Диск. Удаление несуществующей ничего не ломает.
        {
            try {
                JSONObject op = new JSONObject();
                op.put("t", "del");
                op.put("id", id);
                kept.put(op);
            } catch (JSONException ignored) {}
        }
        putOps(ctx, kept);
        p.edit()
            .remove("lastId")
            .remove("lastTs")
            .putInt("done", Math.max(0, p.getInt("done", 0) - 1))
            .putInt("status", kept.length() > 0 ? STATUS_SENDING : STATUS_NONE)
            .apply();
    }

    /** Убрать из очереди операции, которые уже применены (на Диске или в приложении). */
    static synchronized void ack(Context ctx, Set<String> keys) {
        JSONArray ops = getOps(ctx);
        JSONArray kept = new JSONArray();
        for (int i = 0; i < ops.length(); i++) {
            JSONObject op = ops.optJSONObject(i);
            if (op != null && !keys.contains(key(op))) kept.put(op);
        }
        putOps(ctx, kept);
        if (kept.length() == 0) {
            SharedPreferences p = prefs(ctx);
            p.edit().putInt("status", p.contains("lastId") ? STATUS_SAVED : STATUS_NONE).apply();
        }
    }

    /** Свежие цифры абонемента (от приложения или с Диска). ids — тренировки текущего абонемента. */
    static synchronized void setSummary(Context ctx, int done, int total, String email, Set<String> ids) {
        SharedPreferences p = prefs(ctx);
        SharedPreferences.Editor e = p.edit();
        int pendingAdds = 0;
        JSONArray ops = getOps(ctx);
        Set<String> pendingIds = new HashSet<>();
        for (int i = 0; i < ops.length(); i++) {
            JSONObject op = ops.optJSONObject(i);
            if (op == null) continue;
            if ("add".equals(op.optString("t"))) {
                pendingIds.add(op.optString("id"));
                if (ids == null || !ids.contains(op.optString("id"))) pendingAdds++;
            }
        }
        e.putInt("done", done + pendingAdds);
        e.putInt("total", total);
        if (email != null) e.putString("email", email);
        // Последнюю отметку удалили в приложении — больше не показываем её в виджете.
        String lastId = p.getString("lastId", "");
        if (ids != null && !lastId.isEmpty() && !ids.contains(lastId) && !pendingIds.contains(lastId)) {
            e.remove("lastId").remove("lastTs");
        }
        e.apply();
    }

    static synchronized void setStatus(Context ctx, int status) {
        prefs(ctx).edit().putInt("status", status).apply();
    }

    static int status(Context ctx) { return prefs(ctx).getInt("status", STATUS_NONE); }
    static int done(Context ctx) { return prefs(ctx).getInt("done", 0); }
    static int total(Context ctx) { return prefs(ctx).getInt("total", 0); }
    static String email(Context ctx) { return prefs(ctx).getString("email", ""); }
    static long lastTs(Context ctx) { return prefs(ctx).getLong("lastTs", 0); }
}
