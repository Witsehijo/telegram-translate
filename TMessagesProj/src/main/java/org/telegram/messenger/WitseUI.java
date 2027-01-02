package org.telegram.messenger;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.SparseIntArray;

import androidx.core.graphics.ColorUtils;

import org.telegram.ui.ActionBar.Theme;

/**
 * TransGram personalization: colour overrides layered on top of whatever Telegram theme is active,
 * plus a few interface switches. Everything lives in the "witse_ui" preferences.
 */
public class WitseUI {

    public static final int COLOR_OUT_BUBBLE = 0, COLOR_IN_BUBBLE = 1, COLOR_ACCENT = 2, COLOR_LINKS = 3;
    private static final String[] COLOR_PREFS = {"c_out", "c_in", "c_accent", "c_links"};

    private static boolean hideStories;
    private static boolean hidePremium;
    private static boolean hidePhone;
    private static boolean showSeconds;

    public static boolean hideStories() { load(); return hideStories; }
    public static boolean hidePremium() { load(); return hidePremium; }
    public static boolean hidePhone() { load(); return hidePhone; }
    public static boolean showSeconds() { load(); return showSeconds; }

    /** The override table (loads the settings on first use). */
    public static SparseIntArray table() {
        if (!loaded) load();
        return SharedConfig.compactMode ? plainTable : table;
    }

    private static final int[] colors = new int[4];

    /** Colour table consulted before the theme's own colours; null when nothing is overridden. */
    public static volatile SparseIntArray table;

    /** The same without the bubbles' colours, for Telegram's "Plain" message style: their text colours are unreadable without the bubble. */
    private static volatile SparseIntArray plainTable;

    private static volatile boolean loaded;

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("witse_ui", Context.MODE_PRIVATE);
    }

    public static void load() {
        if (loaded || ApplicationLoader.applicationContext == null) return;
        synchronized (WitseUI.class) {
            if (loaded) return;
            try {
                loadInternal();
            } catch (Throwable e) {
                FileLog.e(e);
            }
            loaded = true;
        }
    }

    private static void loadInternal() {
        SharedPreferences p = prefs();
        hideStories = p.getBoolean("hide_stories", false);
        hidePremium = p.getBoolean("hide_premium", false);
        hidePhone = p.getBoolean("hide_phone", false);
        showSeconds = p.getBoolean("show_seconds", false);
        for (int i = 0; i < colors.length; i++) colors[i] = p.getInt(COLOR_PREFS[i], 0);
        rebuild();
    }

    public static void setBool(String key, boolean value) {
        load();
        prefs().edit().putBoolean(key, value).apply();
        switch (key) {
            case "hide_stories": hideStories = value; break;
            case "hide_premium": hidePremium = value; break;
            case "hide_phone": hidePhone = value; break;
            case "show_seconds": showSeconds = value; break;
        }
    }

    public static int getColor(int which) {
        load();
        return colors[which];
    }

    /** 0 resets to the theme's colour. */
    public static void setColor(int which, int color) {
        load();
        colors[which] = color;
        prefs().edit().putInt(COLOR_PREFS[which], color).apply();
        rebuild();
        Theme.refreshThemeColors();
    }

    public static void resetAll() {
        load();
        prefs().edit().clear().apply();
        hideStories = hidePremium = hidePhone = showSeconds = false;
        for (int i = 0; i < colors.length; i++) colors[i] = 0;
        rebuild();
        Theme.refreshThemeColors();
        LocaleController.getInstance().recreateFormatters();
    }

    /** Returns the overridden colour for this theme key, or the given fallback. */
    public static int override(int key, int fallback) {
        SparseIntArray t = table();
        if (t == null) return fallback;
        int i = t.indexOfKey(key);
        return i >= 0 ? t.valueAt(i) : fallback;
    }

    public static boolean isOverridden(int key) {
        SparseIntArray t = table();
        return t != null && t.indexOfKey(key) >= 0;
    }

    private static int contrast(int bg) {
        return ColorUtils.calculateLuminance(bg | 0xff000000) > 0.5 ? 0xff1b1b1b : 0xffffffff;
    }

    private static void rebuild() {
        SparseIntArray t = new SparseIntArray();
        SparseIntArray plain = new SparseIntArray();
        int c = colors[COLOR_OUT_BUBBLE];
        if (c != 0) {
            int text = contrast(c), secondary = ColorUtils.setAlphaComponent(text, 0xa0);
            t.put(Theme.key_chat_outBubble, c);
            t.put(Theme.key_chat_outBubbleSelected, ColorUtils.blendARGB(c, text, 0.12f));
            t.put(Theme.key_chat_outBubbleGradient1, 0);
            t.put(Theme.key_chat_outBubbleGradient2, 0);
            t.put(Theme.key_chat_outBubbleGradient3, 0);
            t.put(Theme.key_chat_outBubbleGradientAnimated, 0);
            t.put(Theme.key_chat_messageTextOut, text);
            t.put(Theme.key_chat_messageLinkOut, text);
            t.put(Theme.key_chat_outTimeText, secondary);
            t.put(Theme.key_chat_outTimeSelectedText, secondary);
            t.put(Theme.key_chat_outSentCheck, secondary);
            t.put(Theme.key_chat_outSentCheckRead, text);
            t.put(Theme.key_chat_outViews, secondary);
            t.put(Theme.key_chat_outReplyLine, text);
            t.put(Theme.key_chat_outReplyNameText, text);
            t.put(Theme.key_chat_outReplyMessageText, secondary);
        }
        c = colors[COLOR_IN_BUBBLE];
        if (c != 0) {
            int text = contrast(c), secondary = ColorUtils.setAlphaComponent(text, 0xa0);
            t.put(Theme.key_chat_inBubble, c);
            t.put(Theme.key_chat_inBubbleSelected, ColorUtils.blendARGB(c, text, 0.12f));
            t.put(Theme.key_chat_messageTextIn, text);
            t.put(Theme.key_chat_inTimeText, secondary);
            t.put(Theme.key_chat_inTimeSelectedText, secondary);
            t.put(Theme.key_chat_inViews, secondary);
        }
        putAccentAndLinks(t);
        putAccentAndLinks(plain);
        table = t.size() == 0 ? null : t;
        plainTable = plain.size() == 0 ? null : plain;
    }

    private static void putAccentAndLinks(SparseIntArray t) {
        int c = colors[COLOR_ACCENT];
        if (c != 0) {
            int onAccent = contrast(c);
            t.put(Theme.key_chats_actionBackground, c);
            t.put(Theme.key_chats_actionPressedBackground, ColorUtils.blendARGB(c, 0xff000000, 0.15f));
            t.put(Theme.key_chats_actionIcon, onAccent);
            t.put(Theme.key_chats_unreadCounter, c);
            t.put(Theme.key_chats_unreadCounterText, onAccent);
            t.put(Theme.key_switchTrackChecked, c);
            t.put(Theme.key_chat_messagePanelSend, c);
            t.put(Theme.key_chat_messagePanelVoiceBackground, c);
            t.put(Theme.key_windowBackgroundWhiteBlueHeader, c);
        }
        c = colors[COLOR_LINKS];
        if (c != 0) {
            t.put(Theme.key_chat_messageLinkIn, c);
            t.put(Theme.key_chat_messageLinkOut, c);
        }
    }
}
