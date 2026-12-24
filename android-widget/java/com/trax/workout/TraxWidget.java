package com.trax.workout;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.RemoteViews;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/** Виджет «Тренировка прошла»: одно нажатие добавляет тренировку в текущий абонемент. */
public class TraxWidget extends AppWidgetProvider {
    static final String ACTION_MARK = "com.trax.workout.widget.MARK";
    static final String ACTION_UNDO = "com.trax.workout.widget.UNDO";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String action = intent.getAction();
        if (ACTION_MARK.equals(action)) {
            // Защита от двойного тапа, пока виджет перерисовывается.
            if (System.currentTimeMillis() - TraxWidgetStore.lastTs(ctx) > 5_000) {
                TraxWidgetStore.addMark(ctx);
                TraxSyncJob.schedule(ctx);
            }
            refreshAll(ctx);
            return;
        }
        if (ACTION_UNDO.equals(action)) {
            TraxWidgetStore.undoMark(ctx);
            if (TraxWidgetStore.getOps(ctx).length() > 0) TraxSyncJob.schedule(ctx);
            refreshAll(ctx);
            return;
        }
        super.onReceive(ctx, intent);
    }

    @Override
    public void onAppWidgetOptionsChanged(Context ctx, AppWidgetManager mgr, int id, Bundle options) {
        // Пользователь поменял размер виджета: перерисовываем под новый размер.
        mgr.updateAppWidget(id, build(ctx, mgr, id));
    }

    @Override
    public void onUpdate(Context ctx, AppWidgetManager mgr, int[] ids) {
        for (int id : ids) mgr.updateAppWidget(id, build(ctx, mgr, id));
        // Если отметка застряла (не было сети), пробуем ещё раз.
        if (TraxWidgetStore.getOps(ctx).length() > 0) TraxSyncJob.schedule(ctx);
    }

    static void refreshAll(Context ctx) {
        AppWidgetManager mgr = AppWidgetManager.getInstance(ctx);
        int[] ids = mgr.getAppWidgetIds(new ComponentName(ctx, TraxWidget.class));
        if (ids == null || ids.length == 0) return;
        for (int id : ids) mgr.updateAppWidget(id, build(ctx, mgr, id));
    }

    private static boolean isToday(long ts) {
        if (ts <= 0) return false;
        Calendar a = Calendar.getInstance();
        Calendar b = Calendar.getInstance();
        b.setTimeInMillis(ts);
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }

    private static PendingIntent broadcast(Context ctx, String action, int code) {
        Intent i = new Intent(ctx, TraxWidget.class).setAction(action);
        return PendingIntent.getBroadcast(ctx, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent openApp(Context ctx) {
        Intent i = ctx.getPackageManager().getLaunchIntentForPackage(ctx.getPackageName());
        if (i == null) i = new Intent(ctx, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(ctx, 3, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static final int SIZE_TINY = 0, SIZE_WIDE = 1, SIZE_TALL = 2, SIZE_BIG = 3;

    /** Размер виджета в dp (в портретной ориентации: ширина минимальная, высота максимальная). */
    private static int sizeClass(AppWidgetManager mgr, int id) {
        Bundle o = mgr.getAppWidgetOptions(id);
        int w = o == null ? 0 : o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0);
        int h = o == null ? 0 : o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0);
        if (w == 0 || h == 0) return SIZE_WIDE;
        if (w >= 140 && h >= 140) return SIZE_BIG;
        if (w < 100 && h < 100) return SIZE_TINY;
        return w >= h ? SIZE_WIDE : SIZE_TALL;
    }

    static RemoteViews build(Context ctx, AppWidgetManager mgr, int id) {
        int size = sizeClass(mgr, id);
        if (size != SIZE_BIG) return buildCompact(ctx, size);
        RemoteViews v = new RemoteViews(ctx.getPackageName(), R.layout.trax_widget);
        int done = TraxWidgetStore.done(ctx);
        int total = TraxWidgetStore.total(ctx);
        long lastTs = TraxWidgetStore.lastTs(ctx);
        boolean marked = isToday(lastTs);
        boolean full = total > 0 && done >= total && !marked;

        v.setTextViewText(R.id.tw_count, total > 0 ? "осталось " + Math.max(0, total - done) : "");
        v.setOnClickPendingIntent(R.id.tw_header, openApp(ctx));

        v.setViewVisibility(R.id.tw_mark, !marked && !full ? View.VISIBLE : View.GONE);
        v.setViewVisibility(R.id.tw_marked, marked ? View.VISIBLE : View.GONE);
        v.setViewVisibility(R.id.tw_full, full ? View.VISIBLE : View.GONE);

        v.setOnClickPendingIntent(R.id.tw_mark, broadcast(ctx, ACTION_MARK, 1));
        v.setOnClickPendingIntent(R.id.tw_undo, broadcast(ctx, ACTION_UNDO, 2));
        v.setOnClickPendingIntent(R.id.tw_open, openApp(ctx));

        if (marked) {
            String time = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(lastTs));
            String status;
            switch (TraxWidgetStore.status(ctx)) {
                case TraxWidgetStore.STATUS_SAVED: status = "сохранено"; break;
                case TraxWidgetStore.STATUS_NEEDS_APP: status = "сохранится в Trax"; break;
                default: status = "отправляется…";
            }
            v.setTextViewText(R.id.tw_marked_sub, "сегодня в " + time + " · " + status);
        }
        return v;
    }

    /** Маленькие размеры: крупно «сколько осталось» и кнопка. */
    private static RemoteViews buildCompact(Context ctx, int size) {
        int layout = size == SIZE_TINY ? R.layout.trax_widget_tiny
            : size == SIZE_TALL ? R.layout.trax_widget_tall : R.layout.trax_widget_wide;
        RemoteViews v = new RemoteViews(ctx.getPackageName(), layout);
        int done = TraxWidgetStore.done(ctx);
        int total = TraxWidgetStore.total(ctx);
        boolean marked = isToday(TraxWidgetStore.lastTs(ctx));
        boolean full = total > 0 && done >= total;

        v.setTextViewText(R.id.tw_left, total > 0 ? String.valueOf(Math.max(0, total - done)) : "–");
        v.setTextViewText(R.id.tw_left_label, marked ? "✓ отмечено" : "осталось");
        v.setTextColor(R.id.tw_left_label, marked ? 0xFFA3FF12 : 0xFF8E95A2);

        PendingIntent mark = broadcast(ctx, ACTION_MARK, 1);
        PendingIntent undo = broadcast(ctx, ACTION_UNDO, 2);
        PendingIntent open = openApp(ctx);

        if (size == SIZE_TINY) {
            // Одна плитка: тап отмечает; если уже отмечено сегодня или абонемент заполнен — открывает приложение.
            v.setOnClickPendingIntent(R.id.tw_root, marked || full ? open : mark);
            return v;
        }
        v.setOnClickPendingIntent(R.id.tw_header, open);
        if (marked) {
            v.setTextViewText(R.id.tw_btn, "Отменить");
            v.setTextViewTextSize(R.id.tw_btn, android.util.TypedValue.COMPLEX_UNIT_SP, 12);
            v.setTextColor(R.id.tw_btn, 0xFFF3F4F6);
            v.setInt(R.id.tw_btn, "setBackgroundResource", R.drawable.trax_widget_btn_dark);
            v.setOnClickPendingIntent(R.id.tw_btn, undo);
        } else if (full) {
            v.setTextViewText(R.id.tw_btn, "Открыть");
            v.setTextViewTextSize(R.id.tw_btn, android.util.TypedValue.COMPLEX_UNIT_SP, 12);
            v.setTextColor(R.id.tw_btn, 0xFFF3F4F6);
            v.setInt(R.id.tw_btn, "setBackgroundResource", R.drawable.trax_widget_btn_dark);
            v.setOnClickPendingIntent(R.id.tw_btn, open);
        } else {
            v.setOnClickPendingIntent(R.id.tw_btn, mark);
        }
        return v;
    }
}
