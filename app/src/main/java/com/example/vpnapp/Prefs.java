package com.example.vpnapp;

import android.content.Context;
import android.content.SharedPreferences;



import java.util.HashSet;
import java.util.Set;

/** Настройки региона, приложений и интерфейса. */
public final class Prefs {

    private static final String FILE = "oda_prefs";
    private static final String KEY_COUNTRY = "country";
    private static final String KEY_EXCLUDED_APPS = "excluded_apps";
    private static final String KEY_KILL_SWITCH = "kill_switch";
    private static final String KEY_TAB = "tab";
    private static final String DEFAULT_COUNTRY = Country.ANY;

    private final SharedPreferences sp;

    public Prefs(Context context) {
        sp = context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
        String savedCountry = sp.getString(KEY_COUNTRY, DEFAULT_COUNTRY);
        String supportedCountry = Country.find(context, savedCountry).code;
        if (!supportedCountry.equals(savedCountry)) {
            sp.edit().putString(KEY_COUNTRY, supportedCountry).apply();
        }
    }

    public String getCountry() {
        return sp.getString(KEY_COUNTRY, DEFAULT_COUNTRY);
    }

    public void setCountry(String code) {
        sp.edit().putString(KEY_COUNTRY, code).apply();
    }

    /**
     * Приложения, которые идут мимо VPN (обычная сеть). Пусто — через VPN все (по умолчанию).
     * Копия: набор из SharedPreferences менять нельзя.
     */
    Set<String> getExcludedApps() {
        return new HashSet<>(sp.getStringSet(KEY_EXCLUDED_APPS, new HashSet<>()));
    }

    void setExcludedApps(Set<String> packages) {
        sp.edit().putStringSet(KEY_EXCLUDED_APPS, new HashSet<>(packages)).apply();
    }

    /** Kill switch по данным системы при последнем подключении: -1 — неизвестно, 0 — нет, 1 — «Постоянная VPN», 2 — ещё и блокировка без VPN. */
    int getKillSwitch() {
        return sp.getInt(KEY_KILL_SWITCH, -1);
    }

    void setKillSwitch(int state) {
        sp.edit().putInt(KEY_KILL_SWITCH, state).apply();
    }

    /** Открытая вкладка главного экрана. */
    int getTab() {
        return sp.getInt(KEY_TAB, 0);
    }

    void setTab(int tab) {
        sp.edit().putInt(KEY_TAB, tab).apply();
    }
}
