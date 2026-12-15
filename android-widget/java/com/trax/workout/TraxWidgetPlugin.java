package com.trax.workout;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONArray;

import java.util.HashSet;
import java.util.Set;

/** Мост между приложением и виджетом: отдаёт отметки из виджета и принимает цифры абонемента. */
@CapacitorPlugin(name = "TraxWidget")
public class TraxWidgetPlugin extends Plugin {

    @PluginMethod
    public void getOps(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("opsJson", TraxWidgetStore.getOps(getContext()).toString());
        call.resolve(ret);
    }

    @PluginMethod
    public void ackOps(PluginCall call) {
        TraxWidgetStore.ack(getContext(), toSet(call.getString("keys", "[]")));
        TraxWidget.refreshAll(getContext());
        call.resolve();
    }

    @PluginMethod
    public void setSummary(PluginCall call) {
        int done = call.getInt("done", 0);
        int total = call.getInt("total", 0);
        String email = call.getString("email", "");
        TraxWidgetStore.setSummary(getContext(), done, total, email, toSet(call.getString("ids", "[]")));
        TraxWidget.refreshAll(getContext());
        call.resolve();
    }

    private static Set<String> toSet(String json) {
        Set<String> out = new HashSet<>();
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) out.add(arr.getString(i));
        } catch (Exception ignored) {}
        return out;
    }
}
