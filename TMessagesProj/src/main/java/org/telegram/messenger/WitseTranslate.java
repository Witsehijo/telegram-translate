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
    // Modelled on the sidebar-translator browser extension, which doesn't get blocked:
    //  * Chrome's own Google endpoint first, and it takes MANY texts in ONE request (a whole chat screen = 1 request)
    //  * Microsoft's free Edge translator as a second, independent service
    //  * a service that refuses is left alone for a while instead of retried
    //  * every translation is remembered on disk, so old messages never cost a request again

    /** An HTTP error from a translation service (429 = too many requests). */
    public static class HttpError extends IOException {
        public final int code;
        HttpError(String service, int code) {
            super(service + " returned " + code + (code == 429 ? " (too many requests)" : ""));
            this.code = code;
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

    public interface ManyCallback {
        void run(ArrayList<Result> results, Exception error);
    }

    // Things you're waiting for (sending, voice text, one message) run right away, two at a time.
    private static final java.util.concurrent.ExecutorService foreground = java.util.concurrent.Executors.newFixedThreadPool(2);
    // Whole chats: one batch at a time with a short gap.
    private static final java.util.concurrent.ExecutorService background = java.util.concurrent.Executors.newSingleThreadExecutor();
    private static long lastBackgroundRequest;
    private static final long BACKGROUND_GAP_MS = 400;

    // ---- the translators ----
    // Pick a main one in Settings → TransGram; every other one that is switched on (and set up) is a fallback,
    // tried in order. A translator that refuses (too many requests, quota, error) is skipped for a while.

    public static final int SVC_DEEPL = 0, SVC_DICT = 1, SVC_MICROSOFT = 2, SVC_GTX = 3, SVC_MOBILE = 4,
        SVC_AZURE = 5, SVC_GCLOUD = 6, SVC_AI = 7, SVC_LIBRE = 8, SVC_LINGVA = 9, SVC_DEVICE = 10;
    public static final int SVC_COUNT = 11;
    private static final String[] SVC_IDS = {"deepl", "google", "microsoft", "google2", "google3", "azure", "gcloud", "ai", "libre", "lingva", "device"};
    private static final String[] SVC_NAMES = {
        "DeepL", "Google (Chrome)", "Microsoft (Edge)", "Google (Translate API)", "Google (website)",
        "Microsoft Azure", "Google Cloud", "AI model", "LibreTranslate", "Lingva", "On this phone (offline)"
    };
    private static final String[] SVC_DESCRIPTIONS = {
        "Best quality. Free key: 500,000 characters a month",
        "Free, no key. What the browser extension uses",
        "Free, no key. Edge's built-in translator",
        "Free, no key",
        "Free, no key. The translate.google.com page",
        "Your own key: 2 million characters a month free",
        "Your own key: 500,000 characters a month free",
        "Your own key: OpenAI, Claude, Gemini, OpenRouter, Groq or any compatible server",
        "Your own or a public LibreTranslate server",
        "Free Google proxy, no key",
        "Never blocked, works offline. Simpler quality; downloads each language once (~30 MB)"
    };
    /** Fallback order (the main translator always goes first). Paid/AI ones after the free ones. */
    private static final int[] DEFAULT_ORDER = {SVC_DEEPL, SVC_AZURE, SVC_GCLOUD, SVC_DICT, SVC_MICROSOFT, SVC_GTX, SVC_MOBILE, SVC_LIBRE, SVC_LINGVA, SVC_AI, SVC_DEVICE};

    public static String serviceName(int svc) { return SVC_NAMES[svc]; }
    public static String serviceDescription(int svc) { return SVC_DESCRIPTIONS[svc]; }
    public static int[] defaultOrder() { return DEFAULT_ORDER.clone(); }

    /** -1 = automatic */
    public static int getPrimary() {
        String id = prefs().getString("primary", "auto");
        for (int i = 0; i < SVC_COUNT; i++) if (SVC_IDS[i].equals(id)) return i;
        return -1;
    }

    public static void setPrimary(int svc) {
        prefs().edit().putString("primary", svc < 0 ? "auto" : SVC_IDS[svc]).apply();
        if (svc >= 0) setEnabled(svc, true);
    }

    public static boolean isEnabled(int svc) {
        return prefs().getBoolean("on_" + SVC_IDS[svc], true);
    }

    public static void setEnabled(int svc, boolean on) {
        prefs().edit().putBoolean("on_" + SVC_IDS[svc], on).apply();
    }

    public static String getSetting(String key) {
        return prefs().getString(key, "");
    }

    public static void setSetting(String key, String value) {
        prefs().edit().putString(key, value == null ? "" : value.trim()).apply();
        resetCooldowns();
    }

    /** Has what it needs (a key, a server address). */
    public static boolean isConfigured(int svc) {
        switch (svc) {
            case SVC_DEEPL: return hasDeepL();
            case SVC_AZURE: return !TextUtils.isEmpty(getSetting("azure_key"));
            case SVC_GCLOUD: return !TextUtils.isEmpty(getSetting("gcloud_key"));
            case SVC_AI: return !TextUtils.isEmpty(getSetting("ai_model")) && (!TextUtils.isEmpty(getSetting("ai_key")) || "custom".equals(getSetting("ai_kind")));
            case SVC_LIBRE: return !TextUtils.isEmpty(getSetting("libre_url"));
            default: return true;
        }
    }

    public static boolean isUsable(int svc) {
        return isConfigured(svc) && isEnabled(svc);
    }

    private static int[] order() {
        ArrayList<Integer> list = new ArrayList<>();
        int primary = getPrimary();
        if (primary >= 0 && isConfigured(primary)) list.add(primary);
        for (int svc : DEFAULT_ORDER) {
            if (svc != primary && isUsable(svc)) list.add(svc);
        }
        if (list.isEmpty()) { // everything switched off: the free ones anyway
            list.add(SVC_DICT);
            list.add(SVC_MICROSOFT);
            list.add(SVC_GTX);
        }
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.get(i);
        return out;
    }

    private static final long[] cooldownUntil = new long[SVC_COUNT];
    private static final long[] cooldownStep = new long[SVC_COUNT]; // doubles while a service keeps refusing

    public static void resetCooldowns() {
        for (int i = 0; i < SVC_COUNT; i++) {
            cooldownUntil[i] = 0;
            cooldownStep[i] = 0;
        }
    }

    private static void coolDown(int svc, Exception e) {
        long ms;
        if (e instanceof HttpError) {
            int code = ((HttpError) e).code;
            if (code == 456) { // DeepL: monthly quota used up
                ms = 60 * 60_000L;
            } else if (code == 429 || code == 403) {
                cooldownStep[svc] = cooldownStep[svc] == 0 ? 90_000L : Math.min(30 * 60_000L, cooldownStep[svc] * 2);
                ms = cooldownStep[svc];
            } else if (code == 401) { // wrong key
                ms = 10 * 60_000L;
            } else if (code >= 500) {
                ms = 30_000L;
            } else {
                ms = 60_000L;
            }
        } else if (e instanceof java.net.UnknownHostException) {
            return; // offline: nothing to do with this service
        } else if (e instanceof UnsupportedLanguage) {
            return;
        } else {
            ms = 15_000L;
        }
        cooldownUntil[svc] = System.currentTimeMillis() + ms;
    }

    /** This translator can't do this language (not an error of the translator). */
    public static class UnsupportedLanguage extends IOException {
        UnsupportedLanguage(String service) {
            super(service + " doesn't support this language");
        }
    }

    /** One translator, no fallback (also used by "Test translators"). */
    public static ArrayList<Result> translateWith(int svc, ArrayList<String> todo, String t) throws Exception {
        ArrayList<Result> done;
        switch (svc) {
            case SVC_DEEPL:
                if (deeplTarget(t) == null) throw new UnsupportedLanguage("DeepL");
                done = deepl(todo, t, getDeepLKey());
                break;
            case SVC_DICT: done = googleDict(todo, t); break;
            case SVC_MICROSOFT: done = microsoft(todo, t); break;
            case SVC_GTX: done = eachOf(todo, t, SVC_GTX); break;
            case SVC_MOBILE: done = eachOf(todo, t, SVC_MOBILE); break;
            case SVC_AZURE: done = azure(todo, t); break;
            case SVC_GCLOUD: done = googleCloud(todo, t); break;
            case SVC_AI: done = ai(todo, t); break;
            case SVC_LIBRE: done = libre(todo, t); break;
            case SVC_LINGVA: done = eachOf(todo, t, SVC_LINGVA); break;
            default: done = WitseOnDevice.translate(todo, t); break;
        }
        if (done == null || done.size() != todo.size()) throw new IOException("Got " + (done == null ? 0 : done.size()) + " translations for " + todo.size() + " texts");
        return done;
    }

    // ---- cache (memory + disk, like the extension's) ----

    private static final int CACHE_MAX = 3000;
    private static java.util.LinkedHashMap<String, Result> cache;
    private static boolean cacheSaveScheduled;

    private static java.io.File cacheFile() {
        return new java.io.File(ApplicationLoader.applicationContext.getFilesDir(), "witse_translations.json");
    }

    private static synchronized java.util.LinkedHashMap<String, Result> cache() {
        if (cache != null) return cache;
        cache = new java.util.LinkedHashMap<String, Result>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Result> eldest) {
                return size() > CACHE_MAX;
            }
        };
        try {
            java.io.File f = cacheFile();
            if (f.exists()) {
                byte[] data = new byte[(int) f.length()];
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                int off = 0, n;
                while (off < data.length && (n = in.read(data, off, data.length - off)) > 0) off += n;
                in.close();
                JSONArray arr = new JSONArray(new String(data, 0, off, "UTF-8"));
                for (int i = 0; i < arr.length(); i++) {
                    JSONArray e = arr.getJSONArray(i);
                    cache.put(e.getString(0), new Result(e.getString(1), e.optString(2), e.optString(3)));
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return cache;
    }

    private static synchronized Result cacheGet(String key) {
        return cache().get(key);
    }

    private static synchronized void cachePut(String key, Result r) {
        cache().put(key, r);
        if (cacheSaveScheduled) return;
        cacheSaveScheduled = true;
        AndroidUtilities.runOnUIThread(() -> Utilities.globalQueue.postRunnable(WitseTranslate::saveCache), 3000);
    }

    private static void saveCache() {
        String json;
        synchronized (WitseTranslate.class) {
            cacheSaveScheduled = false;
            JSONArray arr = new JSONArray();
            for (Map.Entry<String, Result> e : cache().entrySet()) {
                arr.put(new JSONArray().put(e.getKey()).put(e.getValue().text).put(e.getValue().detected).put(e.getValue().provider));
            }
            json = arr.toString();
        }
        try {
            java.io.File tmp = new java.io.File(cacheFile().getPath() + ".tmp");
            java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
            out.write(json.getBytes("UTF-8"));
            out.close();
            tmp.renameTo(cacheFile());
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static String cacheKey(String text, String target) {
        return normalize(target) + "\u0001" + text;
    }

    // ---- entry points ----

    public static void translateAsync(String text, String target, Callback callback) {
        ArrayList<String> one = new ArrayList<>();
        one.add(text);
        runMany(foreground, false, one, target, (r, e) -> callback.run(r != null ? r.get(0) : null, e));
    }

    /** Single message in the background lane (spaced out). */
    public static void translateBackgroundAsync(String text, String target, Callback callback) {
        ArrayList<String> one = new ArrayList<>();
        one.add(text);
        runMany(background, true, one, target, (r, e) -> callback.run(r != null ? r.get(0) : null, e));
    }

    /** Many messages (a chat screen) in as few requests as possible. */
    public static void translateManyBackgroundAsync(ArrayList<String> texts, String target, ManyCallback callback) {
        runMany(background, true, texts, target, callback);
    }

    private static void runMany(java.util.concurrent.ExecutorService pool, boolean spaced, ArrayList<String> texts, String target, ManyCallback callback) {
        pool.execute(() -> {
            ArrayList<Result> r = null;
            Exception err = null;
            try {
                if (spaced && !allCached(texts, target)) {
                    long wait = lastBackgroundRequest + BACKGROUND_GAP_MS - System.currentTimeMillis();
                    if (wait > 0) Thread.sleep(wait);
                    lastBackgroundRequest = System.currentTimeMillis();
                }
                r = translateMany(texts, target);
            } catch (Exception e) {
                err = e;
                FileLog.e(e);
            }
            final ArrayList<Result> fr = r;
            final Exception fe = err;
            AndroidUtilities.runOnUIThread(() -> callback.run(fr, fe));
        });
    }

    private static boolean allCached(ArrayList<String> texts, String target) {
        for (String t : texts) if (cacheGet(cacheKey(t, target)) == null) return false;
        return true;
    }

    /** A sentence for the user explaining why it failed. */
    public static String describe(Exception e) {
        if (e instanceof TranslateFailed) return e.getMessage();
        if (e instanceof java.net.UnknownHostException) return "No internet connection.";
        if (e instanceof java.net.SocketTimeoutException) return "The translation service didn't answer in time.";
        return "The translation service didn't answer.";
    }

    /** Blocking: call it off the main thread. */
    public static Result translate(String text, String target) throws IOException {
        ArrayList<String> one = new ArrayList<>();
        one.add(text);
        return translateMany(one, target).get(0);
    }

    /** Blocking: translates all texts (same order). Cached ones cost nothing; the rest go in one request per service. */
    public static ArrayList<Result> translateMany(ArrayList<String> texts, String target) throws IOException {
        final String t = normalize(target);
        final ArrayList<Result> results = new ArrayList<>(texts.size());
        final ArrayList<Integer> missing = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            Result hit = cacheGet(cacheKey(texts.get(i), target));
            results.add(hit);
            if (hit == null) missing.add(i);
        }
        if (missing.isEmpty()) return results;

        final ArrayList<String> todo = new ArrayList<>();
        for (int i : missing) todo.add(texts.get(i));

        Exception last = null;
        boolean waiting = false, offline = false;
        ArrayList<Result> done = null;
        for (int svc : order()) {
            if (offline && svc != SVC_DEVICE) continue; // no internet: only the phone itself can still translate
            if (System.currentTimeMillis() < cooldownUntil[svc]) {
                waiting = true;
                continue;
            }
            try {
                done = translateWith(svc, todo, t);
                cooldownStep[svc] = 0;
                break;
            } catch (Exception e) {
                done = null;
                if (!(e instanceof UnsupportedLanguage) || last == null) last = e;
                coolDown(svc, e);
                if (e instanceof java.net.UnknownHostException) offline = true;
            }
        }
        if (done == null) {
            if (last instanceof java.net.UnknownHostException || last instanceof java.net.SocketTimeoutException) throw (IOException) last;
            boolean limited = waiting || last instanceof HttpError && (((HttpError) last).code == 429 || ((HttpError) last).code == 403);
            if (limited) {
                throw new TranslateFailed("The translation services are busy (too many requests in a short time). Trying again in a minute or two" + (hasDeepL() ? "." : ". Add a key-based translator in Settings → TransGram to avoid this."), true, last);
            }
            throw new TranslateFailed("The translation service didn't answer" + (last != null && last.getMessage() != null ? " (" + last.getMessage() + ")" : "") + ".", false, last);
        }
        for (int k = 0; k < missing.size(); k++) {
            int i = missing.get(k);
            results.set(i, done.get(k));
            cachePut(cacheKey(texts.get(i), target), done.get(k));
        }
        return results;
    }

    private static ArrayList<Result> eachOf(ArrayList<String> texts, String t, int svc) throws Exception {
        ArrayList<Result> out = new ArrayList<>();
        for (String s : texts) out.add(svc == SVC_GTX ? googleGtx(s, t) : svc == SVC_LINGVA ? lingva(s, t) : googleMobile(s, t));
        return out;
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
        conn.setRequestProperty("User-Agent", UA);
        try {
            if (conn.getResponseCode() != 200) throw new HttpError("Google", conn.getResponseCode());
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
        String url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&dt=t&tl=" + enc(target);
        String q = enc(text);
        String body = q.length() < 1800 ? get(url + "&q=" + q) : post(url, "application/x-www-form-urlencoded;charset=UTF-8", "q=" + q, null, "Google");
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
    private static final String UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36";

    private static String post(String url, String contentType, String body, String auth, String service) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(10000);
        conn.setDoOutput(true);
        conn.setRequestProperty("User-Agent", UA);
        conn.setRequestProperty("Content-Type", contentType);
        if (auth != null) conn.setRequestProperty("Authorization", auth);
        try {
            conn.getOutputStream().write(body.getBytes("UTF-8"));
            if (conn.getResponseCode() != 200) throw new HttpError(service, conn.getResponseCode());
            return readAll(conn);
        } finally {
            conn.disconnect();
        }
    }

    /** Chrome's own translate endpoint (what the browser extension uses first): many texts in one request. */
    private static ArrayList<Result> googleDict(ArrayList<String> texts, String target) throws Exception {
        StringBuilder qs = new StringBuilder();
        for (String t : texts) {
            if (qs.length() > 0) qs.append('&');
            qs.append("q=").append(enc(t));
        }
        String url = "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=auto&tl=" + enc(target);
        String body = qs.length() < 1800
            ? get(url + "&" + qs)
            : post(url, "application/x-www-form-urlencoded;charset=UTF-8", qs.toString(), null, "Google");
        JSONArray data = new JSONArray(body);
        // one text: ["translation","lang"] or [["translation","lang"]]; several: [["t","l"], ...]
        JSONArray rows = texts.size() == 1 && data.length() > 0 && data.get(0) instanceof String ? new JSONArray().put(data) : data;
        ArrayList<Result> out = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            Object row = rows.get(i);
            String text = row instanceof JSONArray ? ((JSONArray) row).optString(0, "") : String.valueOf(row);
            String detected = row instanceof JSONArray ? ((JSONArray) row).optString(1, "") : "";
            if (TextUtils.isEmpty(text)) throw new IOException("Empty translation");
            out.add(new Result(text, detected, "Google"));
        }
        return out;
    }

    private static String msToken;
    private static long msTokenAt;

    private static String msCode(String t) {
        switch (t) {
            case "zh-CN": return "zh-Hans";
            case "zh-TW": return "zh-Hant";
            case "no": return "nb";
            case "tl": return "fil";
            case "sr": return "sr-Latn";
            default: return t;
        }
    }

    /** The free endpoint Microsoft Edge uses for its built-in translator (as the browser extension does). */
    private static ArrayList<Result> microsoft(ArrayList<String> texts, String target) throws Exception {
        String token;
        synchronized (WitseTranslate.class) {
            if (msToken == null || System.currentTimeMillis() - msTokenAt > 8 * 60_000L) {
                HttpURLConnection conn = (HttpURLConnection) new URL("https://edge.microsoft.com/translate/auth").openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("User-Agent", UA);
                try {
                    if (conn.getResponseCode() != 200) throw new HttpError("Microsoft", conn.getResponseCode());
                    msToken = readAll(conn).trim();
                    msTokenAt = System.currentTimeMillis();
                } finally {
                    conn.disconnect();
                }
            }
            token = msToken;
        }
        JSONArray payload = new JSONArray();
        for (String t : texts) payload.put(new JSONObject().put("Text", t));
        String body;
        try {
            body = post("https://api-edge.cognitive.microsofttranslator.com/translate?api-version=3.0&to=" + enc(msCode(target)),
                "application/json", payload.toString(), "Bearer " + token, "Microsoft");
        } catch (HttpError e) {
            if (e.code == 401) {
                synchronized (WitseTranslate.class) { msToken = null; }
            }
            throw e;
        }
        JSONArray data = new JSONArray(body);
        ArrayList<Result> out = new ArrayList<>();
        for (int i = 0; i < data.length(); i++) {
            JSONObject r = data.getJSONObject(i);
            String text = r.getJSONArray("translations").getJSONObject(0).getString("text");
            JSONObject det = r.optJSONObject("detectedLanguage");
            out.add(new Result(text, det != null ? det.optString("language", "") : "", "Microsoft"));
        }
        return out;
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

    private static String trimSlash(String url) {
        url = url.trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://" + url;
        return url;
    }

    /** Microsoft Azure Translator with your own key (free tier: 2M characters a month). */
    private static ArrayList<Result> azure(ArrayList<String> texts, String target) throws Exception {
        JSONArray payload = new JSONArray();
        for (String t : texts) payload.put(new JSONObject().put("Text", t));
        HttpURLConnection conn = (HttpURLConnection) new URL("https://api.cognitive.microsofttranslator.com/translate?api-version=3.0&to=" + enc(msCode(target))).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(10000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Ocp-Apim-Subscription-Key", getSetting("azure_key"));
        String region = getSetting("azure_region");
        if (!TextUtils.isEmpty(region)) conn.setRequestProperty("Ocp-Apim-Subscription-Region", region);
        String body;
        try {
            conn.getOutputStream().write(payload.toString().getBytes("UTF-8"));
            if (conn.getResponseCode() != 200) throw new HttpError("Microsoft Azure", conn.getResponseCode());
            body = readAll(conn);
        } finally {
            conn.disconnect();
        }
        JSONArray data = new JSONArray(body);
        ArrayList<Result> out = new ArrayList<>();
        for (int i = 0; i < data.length(); i++) {
            JSONObject r = data.getJSONObject(i);
            JSONObject det = r.optJSONObject("detectedLanguage");
            out.add(new Result(r.getJSONArray("translations").getJSONObject(0).getString("text"), det != null ? det.optString("language", "") : "", "Microsoft Azure"));
        }
        return out;
    }

    /** Google Cloud Translation (Basic, v2) with your own key (500,000 characters a month free). */
    private static ArrayList<Result> googleCloud(ArrayList<String> texts, String target) throws Exception {
        JSONArray q = new JSONArray();
        for (String t : texts) q.put(t);
        JSONObject payload = new JSONObject().put("q", q).put("target", target).put("format", "text");
        JSONObject res = new JSONObject(post("https://translation.googleapis.com/language/translate/v2?key=" + enc(getSetting("gcloud_key")),
            "application/json", payload.toString(), null, "Google Cloud"));
        JSONArray tr = res.getJSONObject("data").getJSONArray("translations");
        ArrayList<Result> out = new ArrayList<>();
        for (int i = 0; i < tr.length(); i++) {
            JSONObject t = tr.getJSONObject(i);
            out.add(new Result(t.getString("translatedText"), t.optString("detectedSourceLanguage", ""), "Google Cloud"));
        }
        return out;
    }

    /** LibreTranslate server (self-hosted, e.g. on a NAS, or a public one); key optional. */
    private static ArrayList<Result> libre(ArrayList<String> texts, String target) throws Exception {
        JSONArray q = new JSONArray();
        for (String t : texts) q.put(t);
        JSONObject payload = new JSONObject().put("q", q).put("source", "auto").put("target", target.startsWith("zh") ? (target.equals("zh-TW") ? "zt" : "zh") : target).put("format", "text");
        String key = getSetting("libre_key");
        if (!TextUtils.isEmpty(key)) payload.put("api_key", key);
        JSONObject res = new JSONObject(post(trimSlash(getSetting("libre_url")) + "/translate", "application/json", payload.toString(), null, "LibreTranslate"));
        Object tt = res.get("translatedText");
        JSONArray det = res.optJSONArray("detectedLanguage");
        ArrayList<Result> out = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            String text = tt instanceof JSONArray ? ((JSONArray) tt).getString(i) : String.valueOf(tt);
            String lang = det != null && det.optJSONObject(i) != null ? det.optJSONObject(i).optString("language", "") : "";
            out.add(new Result(text, lang, "LibreTranslate"));
        }
        return out;
    }

    /** Lingva: a free front-end for Google Translate. */
    private static Result lingva(String text, String target) throws Exception {
        String base = getSetting("lingva_url");
        if (TextUtils.isEmpty(base)) base = "https://lingva.ml";
        String body = get(trimSlash(base) + "/api/v1/auto/" + enc(target) + "/" + enc(text).replace("+", "%20"));
        JSONObject res = new JSONObject(body);
        String tr = res.optString("translation", "");
        if (TextUtils.isEmpty(tr)) throw new IOException("Empty translation");
        JSONObject info = res.optJSONObject("info");
        return new Result(tr, info != null ? info.optString("detectedSource", "") : "", "Lingva");
    }

    public static final String[][] AI_PRESETS = {
        // kind, name, base URL, suggested model
        {"openai", "OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"},
        {"anthropic", "Claude (Anthropic)", "https://api.anthropic.com", "claude-haiku-5-5"},
        {"gemini", "Gemini (Google AI Studio)", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-flash"},
        {"openrouter", "OpenRouter", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini"},
        {"groq", "Groq", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile"},
        {"custom", "Other / own server (OpenAI-compatible, e.g. Ollama)", "", ""},
    };

    /** An AI model translates the whole batch as a JSON array. */
    private static ArrayList<Result> ai(ArrayList<String> texts, String target) throws Exception {
        final String kind = getSetting("ai_kind");
        final String model = getSetting("ai_model");
        final String key = getSetting("ai_key");
        String base = getSetting("ai_base");
        if (TextUtils.isEmpty(base)) {
            for (String[] p : AI_PRESETS) if (p[0].equals(kind)) base = p[2];
        }
        if (TextUtils.isEmpty(base)) throw new IOException("No server address set for the AI model");
        base = trimSlash(base);
        JSONArray in = new JSONArray();
        for (String t : texts) in.put(t);
        final String instructions = "You translate chat messages. Translate every string in the JSON array the user sends into "
            + languageName(target) + " (" + target + "). Keep the meaning, tone, emoji and line breaks; don't explain anything. "
            + "If a string already is in that language, return it unchanged. Reply with ONLY a JSON array of strings, same length and order.";
        String reply;
        if ("anthropic".equals(kind)) {
            JSONObject payload = new JSONObject()
                .put("model", model)
                .put("max_tokens", 4096)
                .put("system", instructions)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", in.toString())));
            HttpURLConnection conn = (HttpURLConnection) new URL(base + "/v1/messages").openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(60000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("x-api-key", key);
            conn.setRequestProperty("anthropic-version", "2023-06-01");
            try {
                conn.getOutputStream().write(payload.toString().getBytes("UTF-8"));
                if (conn.getResponseCode() != 200) throw new HttpError("Claude", conn.getResponseCode());
                JSONObject res = new JSONObject(readAll(conn));
                JSONArray content = res.getJSONArray("content");
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < content.length(); i++) {
                    JSONObject c = content.getJSONObject(i);
                    if ("text".equals(c.optString("type"))) sb.append(c.optString("text"));
                }
                reply = sb.toString();
            } finally {
                conn.disconnect();
            }
        } else {
            JSONObject payload = new JSONObject()
                .put("model", model)
                .put("temperature", 0)
                .put("messages", new JSONArray()
                    .put(new JSONObject().put("role", "system").put("content", instructions))
                    .put(new JSONObject().put("role", "user").put("content", in.toString())));
            JSONObject res = new JSONObject(post(base + "/chat/completions", "application/json", payload.toString(),
                TextUtils.isEmpty(key) ? null : "Bearer " + key, "AI model"));
            reply = res.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content");
        }
        int a = reply.indexOf('['), b = reply.lastIndexOf(']');
        if (a < 0 || b <= a) throw new IOException("The AI model didn't answer with a list");
        JSONArray outArr = new JSONArray(reply.substring(a, b + 1));
        if (outArr.length() != texts.size()) throw new IOException("The AI model returned " + outArr.length() + " translations for " + texts.size() + " messages");
        ArrayList<Result> out = new ArrayList<>();
        String name = model;
        for (String[] p : AI_PRESETS) if (p[0].equals(kind) && !"custom".equals(kind)) name = p[1] + " · " + model;
        for (int i = 0; i < outArr.length(); i++) out.add(new Result(outArr.getString(i), "", name));
        return out;
    }

    private static ArrayList<Result> deepl(ArrayList<String> texts, String target, String key) throws Exception {
        String host = key.trim().endsWith(":fx") ? "https://api-free.deepl.com" : "https://api.deepl.com";
        JSONArray arr = new JSONArray();
        for (String t : texts) arr.put(t);
        JSONObject payload = new JSONObject().put("text", arr).put("target_lang", deeplTarget(target));
        JSONObject res = new JSONObject(post(host + "/v2/translate", "application/json", payload.toString(), "DeepL-Auth-Key " + key.trim(), "DeepL"));
        JSONArray tr = res.getJSONArray("translations");
        ArrayList<Result> out = new ArrayList<>();
        for (int i = 0; i < tr.length(); i++) {
            JSONObject t = tr.getJSONObject(i);
            out.add(new Result(t.getString("text"), t.optString("detected_source_language"), "DeepL"));
        }
        return out;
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
