package org.telegram.messenger;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.text.TextUtils;
import android.widget.EditText;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.TranslateAlert2;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;

/**
 * Two-way translation for this fork.
 *
 * Incoming: Telegram's own chat translation (translate bar, "Translate" in the message menu) is
 * unlocked without Premium and routed through {@link #translate}, so it works with Google
 * (free, no key) or DeepL (with your own API key).
 *
 * Outgoing: per chat you pick a language. When you press send, the text in the input field is
 * translated into that language and the translation is what gets sent.
 */
public class WitseTranslate {

    public static class Result {
        public final String text;
        public final String detected;
        public final String provider;

        Result(String text, String detected, String provider) {
            this.text = text;
            this.detected = detected == null ? "" : detected;
            this.provider = provider;
        }

        /** True when the input was already in the target language. */
        public boolean alreadyIn(String target) {
            return !TextUtils.isEmpty(detected) && baseLang(detected).equals(baseLang(target));
        }
    }

    public interface Callback {
        void run(Result result, Exception error);
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("witse_translate", Context.MODE_PRIVATE);
    }

    // ---- settings ----

    /** Language your messages in this chat get translated into, or null when off. */
    public static String getOutgoing(long dialogId) {
        String v = prefs().getString("out_" + dialogId, null);
        return TextUtils.isEmpty(v) ? null : v;
    }

    public static void setOutgoing(long dialogId, String lang) {
        SharedPreferences.Editor e = prefs().edit();
        if (TextUtils.isEmpty(lang)) {
            e.remove("out_" + dialogId);
        } else {
            e.putString("out_" + dialogId, lang);
        }
        e.apply();
    }

    public static String getDeepLKey() {
        return prefs().getString("deepl_key", "");
    }

    public static void setDeepLKey(String key) {
        prefs().edit().putString("deepl_key", key == null ? "" : key.trim()).apply();
    }

    public static boolean hasDeepL() {
        return !TextUtils.isEmpty(getDeepLKey());
    }

    public static String languageName(String code) {
        String name = TranslateAlert2.languageName(code);
        return name == null ? code : TranslateAlert2.capitalFirst(name);
    }

    // ---- translation ----

    /** An HTTP error from a translation service (429 = too many requests). */
    public static class HttpError extends IOException {
        public final int code;
        HttpError(String service, int code) {
            super(service + " returned " + code);
            this.code = code;
        }
        boolean isLimit() {
            return code == 429 || code == 403 || code == 503;
        }
    }

    /** Failure that tells the user something useful. */
    public static class TranslateFailed extends IOException {
        public final boolean rateLimited;
        TranslateFailed(String message, boolean rateLimited, Throwable cause) {
            super(message, cause);
            this.rateLimited = rateLimited;
        }
    }

    // Same text + language is never fetched twice (chats re-render, voice text repeats itself).
    private static final android.util.LruCache<String, Result> cache = new android.util.LruCache<>(1000);

    // Things you're waiting for (sending, voice text, one message) run right away, two at a time.
    private static final java.util.concurrent.ExecutorService foreground = java.util.concurrent.Executors.newFixedThreadPool(2);
    // Translating a whole chat goes one message at a time with a short gap: firing 30 requests at once is
    // what makes Google's free endpoint block you for a while.
    private static final java.util.concurrent.ExecutorService background = java.util.concurrent.Executors.newSingleThreadExecutor();
    private static long lastBackgroundRequest;
    private static final long BACKGROUND_GAP_MS = 350;

    // Per service: don't call it again until this time (set after it said "too many requests").
    private static final long[] cooldownUntil = new long[4];
    private static final int SVC_DEEPL = 0, SVC_GTX = 1, SVC_DICT = 2, SVC_MOBILE = 3;
    private static final long COOLDOWN_MS = 2 * 60_000L, COOLDOWN_MAX_MS = 30 * 60_000L;
    private static final long[] cooldownStep = new long[4]; // doubles while a service keeps refusing

    public static void translateAsync(String text, String target, Callback callback) {
        run(foreground, false, text, target, callback);
    }

    /** For translating many messages (a whole chat): spaced out so the free services don't block us. */
    public static void translateBackgroundAsync(String text, String target, Callback callback) {
        run(background, true, text, target, callback);
    }

    private static void run(java.util.concurrent.ExecutorService pool, boolean spaced, String text, String target, Callback callback) {
        final Result cached = cache.get(cacheKey(text, target));
        if (cached != null) {
            AndroidUtilities.runOnUIThread(() -> callback.run(cached, null));
            return;
        }
        pool.execute(() -> {
            Result r = null;
            Exception err = null;
            try {
                if (spaced) {
                    Result c = cache.get(cacheKey(text, target));
                    if (c == null) {
                        long wait = lastBackgroundRequest + BACKGROUND_GAP_MS - System.currentTimeMillis();
                        if (wait > 0) Thread.sleep(wait);
                        lastBackgroundRequest = System.currentTimeMillis();
                    }
                }
                r = translate(text, target);
            } catch (Exception e) {
                err = e;
                FileLog.e(e);
            }
            final Result fr = r;
            final Exception fe = err;
            AndroidUtilities.runOnUIThread(() -> callback.run(fr, fe));
        });
    }

    private static String cacheKey(String text, String target) {
        return normalize(target) + "\u0001" + text;
    }

    /** A sentence for the user explaining why it failed. */
    public static String describe(Exception e) {
        if (e instanceof TranslateFailed) return e.getMessage();
        if (e instanceof java.net.UnknownHostException) return "No internet connection.";
        if (e instanceof java.net.SocketTimeoutException) return "The translation service didn't answer in time.";
        return "The translation service didn't answer.";
    }

    /**
     * Blocking: call it off the main thread. DeepL first when a key is set, then three Google services in turn.
     * A service that says "too many requests" is skipped for a while; if everything fails it waits a moment and
     * tries once more.
     */
    public static Result translate(String text, String target) throws IOException {
        final String t = normalize(target);
        final String ck = cacheKey(text, target);
        Result c = cache.get(ck);
        if (c != null) return c;
        IOException last = null;
        boolean limited = false;
        for (int attempt = 0; attempt < 2; attempt++) {
            if (attempt == 1 && limited) break; // refused for too many requests: asking again right away only prolongs it
            if (attempt == 1) {
                try {
                    Thread.sleep(1500);
                } catch (InterruptedException ignore) {}
            }
            for (int svc = 0; svc < 4; svc++) {
                if (System.currentTimeMillis() < cooldownUntil[svc]) {
                    limited = true;
                    continue;
                }
                try {
                    Result r;
                    switch (svc) {
                        case SVC_DEEPL:
                            String key = getDeepLKey();
                            if (TextUtils.isEmpty(key) || deeplTarget(t) == null) continue;
                            r = deepl(text, t, key);
                            break;
                        case SVC_GTX: r = googleGtx(text, t); break;
                        case SVC_DICT: r = googleDict(text, t); break;
                        default: r = googleMobile(text, t); break;
                    }
                    cache.put(ck, r);
                    cooldownStep[svc] = 0;
                    return r;
                } catch (HttpError e) {
                    last = e;
                    if (e.isLimit() || (svc == SVC_DEEPL && e.code == 456)) { // 456 = DeepL quota used up
                        if (svc == SVC_DEEPL) {
                            cooldownUntil[svc] = System.currentTimeMillis() + 30 * 60_000L;
                        } else {
                            cooldownStep[svc] = cooldownStep[svc] == 0 ? COOLDOWN_MS : Math.min(COOLDOWN_MAX_MS, cooldownStep[svc] * 2);
                            cooldownUntil[svc] = System.currentTimeMillis() + cooldownStep[svc];
                        }
                        limited = true;
                    }
                } catch (Exception e) {
                    last = e instanceof IOException ? (IOException) e : new IOException(e);
                }
            }
            if (last instanceof java.net.UnknownHostException) break; // offline: waiting won't help
        }
        if (limited) {
            throw new TranslateFailed("Google is limiting free translations right now (too many in a short time). Try again in a minute" + (hasDeepL() ? "." : ", or add a free DeepL key in Settings → TransGram."), true, last);
        }
        throw last instanceof java.net.UnknownHostException || last instanceof java.net.SocketTimeoutException ? last
            : new TranslateFailed("The translation service didn't answer" + (last != null && last.getMessage() != null ? " (" + last.getMessage() + ")" : "") + ".", false, last);
    }

    private static String normalize(String code) {
        if (code == null) return "en";
        String c = code.replace('_', '-');
        String l = c.toLowerCase();
        if (l.equals("nb") || l.equals("nn")) return "no";
        if (l.startsWith("zh")) return (l.contains("tw") || l.contains("hant") || l.contains("hk")) ? "zh-TW" : "zh-CN";
        int dash = c.indexOf('-');
        return dash > 0 ? c.substring(0, dash).toLowerCase() : l;
    }

    private static String baseLang(String code) {
        String c = code.toLowerCase().replace('_', '-');
        if (c.startsWith("zh")) return (c.contains("tw") || c.contains("hant")) ? "zh-tw" : "zh-cn";
        if (c.equals("nb") || c.equals("nn")) return "no";
        if (c.equals("iw")) return "he";
        int dash = c.indexOf('-');
        return dash > 0 ? c.substring(0, dash) : c;
    }

    private static final Map<String, String> DEEPL = new HashMap<>();
    static {
        String[][] m = {
            {"ar", "AR"}, {"bg", "BG"}, {"cs", "CS"}, {"da", "DA"}, {"de", "DE"}, {"el", "EL"},
            {"en", "EN-GB"}, {"es", "ES"}, {"et", "ET"}, {"fi", "FI"}, {"fr", "FR"}, {"hu", "HU"},
            {"id", "ID"}, {"it", "IT"}, {"ja", "JA"}, {"ko", "KO"}, {"lt", "LT"}, {"lv", "LV"},
            {"no", "NB"}, {"nl", "NL"}, {"pl", "PL"}, {"pt", "PT-PT"}, {"ro", "RO"}, {"ru", "RU"},
            {"sk", "SK"}, {"sl", "SL"}, {"sv", "SV"}, {"tr", "TR"}, {"uk", "UK"},
            {"zh-CN", "ZH-HANS"}, {"zh-TW", "ZH-HANT"}
        };
        for (String[] p : m) DEEPL.put(p[0], p[1]);
    }

    private static String deeplTarget(String t) {
        return DEEPL.get(t);
    }

    private static String enc(String s) throws IOException {
        return URLEncoder.encode(s, "UTF-8");
    }

    private static String get(String url) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36");
        try {
            if (conn.getResponseCode() != 200) throw new HttpError("Google Translate", conn.getResponseCode());
            return readAll(conn);
        } finally {
            conn.disconnect();
        }
    }

    private static String readAll(HttpURLConnection conn) throws IOException {
        java.io.InputStream in = conn.getInputStream();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toString("UTF-8");
    }

    private static Result googleGtx(String text, String target) throws Exception {
        // POST body so long messages don't hit URL length limits
        HttpURLConnection conn = (HttpURLConnection) new URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&dt=t&tl=" + enc(target)).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        conn.setDoOutput(true);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36");
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8");
        String body;
        try {
            conn.getOutputStream().write(("q=" + enc(text)).getBytes("UTF-8"));
            if (conn.getResponseCode() != 200) throw new HttpError("Google Translate", conn.getResponseCode());
            body = readAll(conn);
        } finally {
            conn.disconnect();
        }
        JSONArray root = new JSONArray(body);
        JSONArray segs = root.getJSONArray(0);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segs.length(); i++) {
            JSONArray seg = segs.optJSONArray(i);
            if (seg == null || seg.isNull(0)) continue;
            sb.append(seg.optString(0));
        }
        String detected = root.length() > 2 && !root.isNull(2) ? root.optString(2) : "";
        if (sb.length() == 0) throw new IOException("Empty translation");
        return new Result(sb.toString(), detected, "Google");
    }

    /** Second Google endpoint (the one Chrome's translate bubble uses). */
    private static Result googleDict(String text, String target) throws Exception {
        String body = get("https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=auto&tl=" + enc(target) + "&q=" + enc(text));
        JSONArray root = new JSONArray(body);
        Object first = root.get(0);
        if (first instanceof JSONArray) {
            JSONArray a = (JSONArray) first;
            return new Result(a.getString(0), a.optString(1, ""), "Google");
        }
        return new Result(root.getString(0), "", "Google");
    }

    /** Third Google service: the mobile web page (separate limits from the two APIs above). */
    private static Result googleMobile(String text, String target) throws Exception {
        String url = "https://translate.google.com/m?sl=auto&hl=en&tl=" + enc(target) + "&q=" + enc(text);
        if (url.length() > 7000) throw new IOException("Too long for the mobile page");
        String html = get(url);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("class=\"result-container\">(.*?)</div>", java.util.regex.Pattern.DOTALL).matcher(html);
        if (!m.find()) throw new IOException("Unexpected page from Google");
        String out = android.text.Html.fromHtml(m.group(1)).toString().trim();
        if (out.isEmpty()) throw new IOException("Empty translation");
        return new Result(out, "", "Google");
    }

    private static Result deepl(String text, String target, String key) throws Exception {
        String host = key.trim().endsWith(":fx") ? "https://api-free.deepl.com" : "https://api.deepl.com";
        HttpURLConnection conn = (HttpURLConnection) new URL(host + "/v2/translate").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "DeepL-Auth-Key " + key.trim());
        conn.setRequestProperty("Content-Type", "application/json");
        JSONObject payload = new JSONObject()
            .put("text", new JSONArray().put(text))
            .put("target_lang", deeplTarget(target));
        try {
            conn.getOutputStream().write(payload.toString().getBytes("UTF-8"));
            if (conn.getResponseCode() != 200) throw new HttpError("DeepL", conn.getResponseCode());
            JSONObject res = new JSONObject(readAll(conn));
            JSONObject t = res.getJSONArray("translations").getJSONObject(0);
            return new Result(t.getString("text"), t.optString("detected_source_language"), "DeepL");
        } finally {
            conn.disconnect();
        }
    }

    // ---- learn mode: show both languages under every message ----

    /** This build shows every message in both languages (TransGram Learn). */
    public static final boolean LEARN = true;

    private static final String SEPARATOR = "\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500";

    private static String norm(CharSequence s) {
        return s == null ? "" : s.toString().trim().replaceAll("\\s+", " ").toLowerCase();
    }

    private static String origKey(long dialogId, CharSequence sent) {
        return "orig_" + dialogId + "_" + Integer.toHexString(norm(sent).hashCode());
    }

    /** Remember what I typed, keyed by the translation that was actually sent. */
    public static void rememberOriginal(long dialogId, String sent, String typed) {
        if (!LEARN || TextUtils.isEmpty(sent) || TextUtils.isEmpty(typed)) return;
        prefs().edit().putString(origKey(dialogId, sent), typed).apply();
    }

    public static String lookupOriginal(long dialogId, CharSequence sent) {
        if (!LEARN || TextUtils.isEmpty(sent)) return null;
        return prefs().getString(origKey(dialogId, sent), null);
    }

    /** True when messages in this chat should be shown in both languages. */
    public static boolean isBilingualChat(long dialogId) {
        return LEARN && getOutgoing(dialogId) != null;
    }

    /** My language on top, a thin line, then the other language in italics. */
    public static CharSequence bilingual(CharSequence mine, CharSequence other) {
        if (TextUtils.isEmpty(other) || norm(mine).equals(norm(other))) return mine;
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder(mine);
        sb.append('\n');
        int s = sb.length();
        sb.append(SEPARATOR);
        sb.setSpan(new android.text.style.ForegroundColorSpan(0x80888888), s, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append('\n');
        s = sb.length();
        sb.append(other);
        sb.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.ITALIC), s, sb.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb;
    }

    public static String bilingualPlain(String mine, String other) {
        if (TextUtils.isEmpty(other) || norm(mine).equals(norm(other))) return mine;
        return mine + "\n" + SEPARATOR + "\n" + other;
    }

    // ---- captions on photos / videos / files ----

    private static final ThreadLocal<Boolean> bypass = new ThreadLocal<>();

    /** Runs r with caption translation switched off (used to resend after translating). */
    public static void runBypassed(Runnable r) {
        bypass.set(true);
        try {
            r.run();
        } finally {
            bypass.set(false);
        }
    }

    /**
     * If outgoing translation is on for this chat and any caption is non-empty, translates them
     * and calls onDone (UI thread) with the list (same size, untranslatable/failed entries kept),
     * then returns true. Returns false when there's nothing to do, so the caller sends as normal.
     */
    public static boolean translateCaptions(long dialogId, MessageObject editing, ArrayList<String> texts, Utilities.Callback<ArrayList<String>> onDone) {
        if (Boolean.TRUE.equals(bypass.get()) || editing != null || texts == null) return false;
        final String lang = getOutgoing(dialogId);
        if (lang == null) return false;
        boolean any = false;
        for (String t : texts) if (t != null && t.trim().length() > 0) any = true;
        if (!any) return false;

        final ArrayList<String> out = new ArrayList<>(texts);
        final int[] pending = {0};
        final boolean[] failed = {false};
        final Exception[] lastError = {null};
        for (String t : texts) if (t != null && t.trim().length() > 0) pending[0]++;
        for (int i = 0; i < texts.size(); i++) {
            final String t = texts.get(i);
            if (t == null || t.trim().length() == 0) continue;
            final int index = i;
            translateAsync(t, lang, (r, err) -> {
                if (r != null) {
                    if (!r.alreadyIn(lang)) {
                        out.set(index, r.text);
                        rememberOriginal(dialogId, r.text, t);
                    }
                } else {
                    failed[0] = true;
                    lastError[0] = err;
                }
                if (--pending[0] == 0) {
                    if (failed[0]) {
                        android.widget.Toast.makeText(ApplicationLoader.applicationContext, "Caption sent as typed. " + describe(lastError[0]), android.widget.Toast.LENGTH_LONG).show();
                    }
                    onDone.run(out);
                }
            });
        }
        return true;
    }

    // ---- UI ----

    /** Chat menu entry: pick the language your messages in this chat are sent in. */
    public static void showOutgoingPicker(BaseFragment fragment, long dialogId, Runnable onChanged) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        final String current = getOutgoing(dialogId);

        LinkedHashSet<String> codes = new LinkedHashSet<>();
        for (TranslateController.Language l : TranslateController.getSuggestedLanguages(null)) codes.add(l.code);
        for (TranslateController.Language l : TranslateController.getLanguages()) codes.add(l.code);

        final ArrayList<String> values = new ArrayList<>();
        final ArrayList<CharSequence> labels = new ArrayList<>();
        values.add(null);
        labels.add((current == null ? "✓ " : "") + (LEARN ? "Off — send what I type, show one language" : "Off — send what I type"));
        values.add("__deepl__");
        labels.add(hasDeepL() ? "DeepL key: set (tap to change)" : "Use DeepL (optional API key)…");
        for (String c : codes) {
            values.add(c);
            labels.add((c.equals(current) ? "✓ " : "") + languageName(c));
        }

        AlertDialog.Builder b = new AlertDialog.Builder(activity, fragment.getResourceProvider());
        b.setTitle("Translate my messages to");
        b.setItems(labels.toArray(new CharSequence[0]), (dialog, which) -> {
            String v = values.get(which);
            if ("__deepl__".equals(v)) {
                showDeepLKeyDialog(fragment);
                return;
            }
            setOutgoing(dialogId, v);
            if (LEARN && v != null) {
                TranslateController tc = MessagesController.getInstance(fragment.getCurrentAccount()).getTranslateController();
                tc.setHideTranslateDialog(dialogId, false, true);
                tc.toggleTranslatingDialog(dialogId, true);
            }
            if (onChanged != null) onChanged.run();
        });
        fragment.showDialog(b.create());
    }

    public static void showDeepLKeyDialog(BaseFragment fragment) {
        Activity activity = fragment.getParentActivity();
        if (activity == null) return;
        EditText field = new EditText(activity);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        field.setHint("xxxxxxxx-xxxx-…:fx");
        field.setText(getDeepLKey());
        field.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, fragment.getResourceProvider()));
        field.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, fragment.getResourceProvider()));
        FrameLayout box = new FrameLayout(activity);
        box.addView(field, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 24, 4, 24, 0));

        AlertDialog.Builder b = new AlertDialog.Builder(activity, fragment.getResourceProvider());
        b.setTitle("DeepL API key");
        b.setMessage("Optional. Leave empty to use Google Translate (free, no key). Free DeepL keys end in :fx. If DeepL fails or doesn't support a language, Google is used.");
        b.setView(box);
        b.setPositiveButton("Save", (d, w) -> setDeepLKey(field.getText().toString()));
        b.setNegativeButton("Cancel", null);
        fragment.showDialog(b.create());
    }
}
