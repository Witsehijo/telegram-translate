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
import org.telegram.tlgen.TLGen_User;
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
        return getSetting("deepl_key");
    }

    public static void setDeepLKey(String key) {
        setSetting("deepl_key", key);
    }

    /** Language the live voice text is also shown in while recording; null = off. Russian unless changed. */
    public static String getVoiceLang() {
        String v = prefs().getString("voice_lang", "ru");
        return TextUtils.isEmpty(v) ? null : v;
    }

    public static void setVoiceLang(String lang) {
        prefs().edit().putString("voice_lang", lang == null ? "" : lang).apply();
    }

    /** A flag-ish marker for a language code (falls back to the code itself). */
    public static String flag(String code) {
        if (code == null) return "";
        switch (normalize(code)) {
            case "ru": return "\uD83C\uDDF7\uD83C\uDDFA";
            case "en": return "\uD83C\uDDEC\uD83C\uDDE7";
            case "nl": return "\uD83C\uDDF3\uD83C\uDDF1";
            case "fr": return "\uD83C\uDDEB\uD83C\uDDF7";
            case "de": return "\uD83C\uDDE9\uD83C\uDDEA";
            case "es": return "\uD83C\uDDEA\uD83C\uDDF8";
            case "it": return "\uD83C\uDDEE\uD83C\uDDF9";
            case "uk": return "\uD83C\uDDFA\uD83C\uDDE6";
            case "pl": return "\uD83C\uDDF5\uD83C\uDDF1";
            case "pt": return "\uD83C\uDDF5\uD83C\uDDF9";
            case "tr": return "\uD83C\uDDF9\uD83C\uDDF7";
            default: return code.toUpperCase() + ":";
        }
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
            this(service, code, null);
        }
        HttpError(String service, int code, String detail) {
            super(service + " returned " + code + (code == 429 ? " (too many requests)" : "") + (TextUtils.isEmpty(detail) ? "" : ": " + detail));
            this.code = code;
        }
        static HttpError of(String service, HttpURLConnection conn) throws IOException {
            return new HttpError(service, conn.getResponseCode(), errorDetail(conn));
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
    // Settings → TransGram → Translator order: one list, tried top to bottom. Every one that is switched on (and
    // set up) is used in that order. A translator that refuses (too many requests, quota, error) is skipped for a while.

    public static final int SVC_DEEPL = 0, SVC_DICT = 1, SVC_MICROSOFT = 2, SVC_GTX = 3, SVC_MOBILE = 4,
        SVC_AZURE = 5, SVC_GCLOUD = 6, SVC_AI = 7, SVC_LIBRE = 8, SVC_LINGVA = 9, SVC_DEVICE = 10;
    public static final int SVC_COUNT = 11;
    private static final String[] SVC_IDS = {"deepl", "google", "microsoft", "google2", "google3", "azure", "gcloud", "ai", "libre", "lingva", "device"};
    private static final String[] SVC_NAMES = {
        "DeepL", "Google (Chrome)", "Microsoft (free, discontinued)", "Google (Translate API)", "Google (website)",
        "Microsoft Azure", "Google Cloud", "AI model", "LibreTranslate", "Lingva", "On this phone (offline)"
    };
    private static final String[] SVC_DESCRIPTIONS = {
        "Best quality. Free key: 500,000 characters a month",
        "Free, no key. What the browser extension uses",
        "Microsoft shut down Edge's free translator; use Microsoft Azure instead",
        "Free, no key",
        "Free, no key. The translate.google.com page",
        "Your own key: 2 million characters a month free",
        "Your own key: 500,000 characters a month free",
        "Your own key: OpenAI, Claude, Gemini, OpenRouter, Groq or any compatible server",
        "Your own or a public LibreTranslate server",
        "Free Google proxy, no key",
        "Never blocked, works offline. Simpler quality; downloads each language once (~30 MB)"
    };
    /** Default priority order (key-based first, then the free ones, AI, offline last). */
    private static final int[] DEFAULT_ORDER = {SVC_DEEPL, SVC_AZURE, SVC_GCLOUD, SVC_DICT, SVC_GTX, SVC_MOBILE, SVC_LIBRE, SVC_LINGVA, SVC_AI, SVC_DEVICE};

    public static String serviceName(int svc) { return SVC_NAMES[svc]; }
    public static String serviceDescription(int svc) { return SVC_DESCRIPTIONS[svc]; }
    public static int[] defaultOrder() { return DEFAULT_ORDER.clone(); }

    // ---- priority order ----
    // One list, top = tried first. Stored as ids ("deepl,google,…"), so it survives new translators being added.

    /** The full priority list (every translator except the discontinued Microsoft one), top first. */
    public static int[] getOrder() {
        ArrayList<Integer> list = new ArrayList<>();
        String saved = prefs().getString("order", null);
        if (saved == null) {
            // older versions: a "main translator" in front of the default order
            String id = prefs().getString("primary", "auto");
            for (int i = 0; i < SVC_COUNT; i++) if (i != SVC_MICROSOFT && SVC_IDS[i].equals(id)) list.add(i);
        } else {
            for (String id : saved.split(",")) {
                for (int i = 0; i < SVC_COUNT; i++) {
                    if (i != SVC_MICROSOFT && SVC_IDS[i].equals(id.trim()) && !list.contains(i)) list.add(i);
                }
            }
        }
        for (int svc : DEFAULT_ORDER) if (!list.contains(svc)) list.add(svc);
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.get(i);
        return out;
    }

    public static void setOrder(int[] order) {
        StringBuilder sb = new StringBuilder();
        for (int svc : order) {
            if (sb.length() > 0) sb.append(',');
            sb.append(SVC_IDS[svc]);
        }
        prefs().edit().putString("order", sb.toString()).remove("primary").apply();
        resetCooldowns();
    }

    /** Back to the default order (paid/key ones first, then free, AI, offline). */
    public static void resetOrder() {
        prefs().edit().remove("order").remove("primary").apply();
        resetCooldowns();
    }

    public static boolean isDefaultOrder() {
        return java.util.Arrays.equals(getOrder(), DEFAULT_ORDER);
    }

    /** Moves one translator to position `to` (0 = top). */
    public static void move(int svc, int to) {
        int[] order = getOrder();
        ArrayList<Integer> list = new ArrayList<>();
        for (int s : order) if (s != svc) list.add(s);
        list.add(Math.max(0, Math.min(to, list.size())), svc);
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.get(i);
        setOrder(out);
    }

    /** The translator that is actually tried first right now (first one that's on and set up), or -1. */
    public static int getPrimary() {
        for (int svc : getOrder()) if (isUsable(svc)) return svc;
        return -1;
    }

    /** Puts a translator at the top of the list and switches it on. -1 = default order. */
    public static void setPrimary(int svc) {
        if (svc < 0) {
            resetOrder();
            return;
        }
        setEnabled(svc, true);
        move(svc, 0);
    }

    public static boolean isEnabled(int svc) {
        return prefs().getBoolean("on_" + SVC_IDS[svc], true);
    }

    public static void setEnabled(int svc, boolean on) {
        prefs().edit().putBoolean("on_" + SVC_IDS[svc], on).apply();
    }

    // API keys are stored encrypted with a key kept in the Android Keystore (it never leaves the phone's
    // secure hardware), so they can't be read from a copy of the app's files. Decrypted values stay in memory.
    private static final String[] SECRET_SETTINGS = {"deepl_key", "azure_key", "gcloud_key", "ai_key", "libre_key"};
    private static final String SECRET_PREFIX = "enc1:";
    private static final HashMap<String, String> secretCache = new HashMap<>();

    private static boolean isSecret(String key) {
        for (String k : SECRET_SETTINGS) if (k.equals(key)) return true;
        return key.startsWith("ai_key_"); // the AI key kept per service, so switching back and forth keeps them
    }

    private static javax.crypto.SecretKey keystoreKey() throws Exception {
        java.security.KeyStore ks = java.security.KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        java.security.Key existing = ks.getKey("witse_secrets", null);
        if (existing instanceof javax.crypto.SecretKey) return (javax.crypto.SecretKey) existing;
        javax.crypto.KeyGenerator gen = javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new android.security.keystore.KeyGenParameterSpec.Builder("witse_secrets",
            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT | android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build());
        return gen.generateKey();
    }

    private static String encrypt(String plain) throws Exception {
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        c.init(javax.crypto.Cipher.ENCRYPT_MODE, keystoreKey());
        byte[] iv = c.getIV();
        byte[] ct = c.doFinal(plain.getBytes("UTF-8"));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return android.util.Base64.encodeToString(out, android.util.Base64.NO_WRAP);
    }

    private static String decrypt(String b64) throws Exception {
        byte[] in = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP);
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        c.init(javax.crypto.Cipher.DECRYPT_MODE, keystoreKey(), new javax.crypto.spec.GCMParameterSpec(128, in, 0, 12));
        return new String(c.doFinal(in, 12, in.length - 12), "UTF-8");
    }

    public static String getSetting(String key) {
        if (!isSecret(key)) return prefs().getString(key, "");
        synchronized (secretCache) {
            String cached = secretCache.get(key);
            if (cached != null) return cached;
            String raw = prefs().getString(key, "");
            String value;
            if (raw.startsWith(SECRET_PREFIX)) {
                try {
                    value = decrypt(raw.substring(SECRET_PREFIX.length()));
                } catch (Throwable e) {
                    FileLog.e(e); // keystore key gone (e.g. restored to another phone): the key has to be entered again
                    value = "";
                }
            } else {
                value = raw;
                if (!raw.isEmpty()) storeSecret(key, raw); // older version kept it readable: encrypt it now
            }
            secretCache.put(key, value);
            return value;
        }
    }

    private static void storeSecret(String key, String value) {
        String stored = value;
        if (!value.isEmpty()) {
            try {
                stored = SECRET_PREFIX + encrypt(value);
            } catch (Throwable e) {
                FileLog.e(e); // no usable keystore: keep it as before rather than lose it
            }
        }
        prefs().edit().putString(key, stored).apply();
    }

    public static void setSetting(String key, String value) {
        final String v = value == null ? "" : value.trim();
        if (isSecret(key)) {
            synchronized (secretCache) {
                storeSecret(key, v);
                secretCache.put(key, v);
            }
        } else {
            prefs().edit().putString(key, v).apply();
        }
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
        for (int svc : getOrder()) {
            if (isUsable(svc)) list.add(svc);
        }
        if (list.isEmpty()) { // everything switched off: the free ones anyway
            list.add(SVC_DICT);
            list.add(SVC_GTX);
            list.add(SVC_DEVICE);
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
        return translateWith(svc, todo, t, null);
    }

    /** context: recent chat lines ("Me: …", "Anna: …"), oldest first; only the AI translator uses them. */
    public static ArrayList<Result> translateWith(int svc, ArrayList<String> todo, String t, ArrayList<String> context) throws Exception {
        return translateWith(svc, todo, t, context, AI_TIMEOUT_MS);
    }

    private static ArrayList<Result> translateWith(int svc, ArrayList<String> todo, String t, ArrayList<String> context, int aiTimeoutMs) throws Exception {
        ArrayList<Result> done;
        switch (svc) {
            case SVC_DEEPL:
                if (deeplTarget(t) == null) throw new UnsupportedLanguage("DeepL");
                done = deepl(todo, t, getDeepLKey());
                break;
            case SVC_DICT: done = googleDict(todo, t); break;
            case SVC_MICROSOFT: throw new IOException("Microsoft shut down Edge's free translator (it answers 404). Use Microsoft Azure with a free key instead.");
            case SVC_GTX: done = eachOf(todo, t, SVC_GTX); break;
            case SVC_MOBILE: done = eachOf(todo, t, SVC_MOBILE); break;
            case SVC_AZURE: done = azure(todo, t); break;
            case SVC_GCLOUD: done = googleCloud(todo, t); break;
            case SVC_AI: done = ai(todo, t, context, aiTimeoutMs); break;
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
        AndroidUtilities.runOnUIThread(() -> Utilities.globalQueue.postRunnable(WitseTranslate::saveCache), 10000);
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

    /** Forget every saved translation (memory and disk). */
    public static void clearCache() {
        synchronized (WitseTranslate.class) {
            cache().clear();
        }
        try {
            cacheFile().delete();
        } catch (Throwable ignore) {}
        resetCooldowns();
    }

    public static synchronized int cacheSize() {
        return cache().size();
    }

    private static String cacheKey(String text, String target) {
        return normalize(target) + "\u0001" + text;
    }

    // ---- entry points ----

    public static void translateAsync(String text, String target, Callback callback) {
        translateAsync(text, target, null, callback);
    }

    public static void translateAsync(String text, String target, ArrayList<String> context, Callback callback) {
        ArrayList<String> one = new ArrayList<>();
        one.add(text);
        runMany(foreground, false, one, target, context, (r, e) -> callback.run(r != null ? r.get(0) : null, e));
    }

    /** Single message in the background lane (spaced out). */
    public static void translateBackgroundAsync(String text, String target, Callback callback) {
        ArrayList<String> one = new ArrayList<>();
        one.add(text);
        runMany(background, true, one, target, null, (r, e) -> callback.run(r != null ? r.get(0) : null, e));
    }

    /** Many messages (a chat screen) in as few requests as possible. */
    public static void translateManyBackgroundAsync(ArrayList<String> texts, String target, ManyCallback callback) {
        translateManyBackgroundAsync(texts, target, null, callback);
    }

    public static void translateManyBackgroundAsync(ArrayList<String> texts, String target, ArrayList<String> context, ManyCallback callback) {
        runMany(background, true, texts, target, context, callback);
    }

    private static void runMany(java.util.concurrent.ExecutorService pool, boolean spaced, ArrayList<String> texts, String target, ArrayList<String> context, ManyCallback callback) {
        pool.execute(() -> {
            ArrayList<Result> r = null;
            Exception err = null;
            try {
                if (spaced && !allCached(texts, target)) {
                    long wait = lastBackgroundRequest + BACKGROUND_GAP_MS - System.currentTimeMillis();
                    if (wait > 0) Thread.sleep(wait);
                    lastBackgroundRequest = System.currentTimeMillis();
                }
                r = translateMany(texts, target, context);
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
        return translateMany(texts, target, null);
    }

    public static ArrayList<Result> translateMany(ArrayList<String> texts, String target, ArrayList<String> context) throws IOException {
        final String t = normalize(target);
        final ArrayList<Result> results = new ArrayList<>(texts.size());
        final ArrayList<Integer> missing = new ArrayList<>();
        final boolean skip = skipTrivial();
        for (int i = 0; i < texts.size(); i++) {
            Result hit = skip && isTrivial(texts.get(i)) ? new Result(texts.get(i), "", "") : cacheGet(cacheKey(texts.get(i), target));
            results.add(hit);
            if (hit == null) missing.add(i);
        }
        if (missing.isEmpty()) return results;

        final ArrayList<String> todo = new ArrayList<>();
        for (int i : missing) todo.add(texts.get(i));

        Exception last = null;
        boolean waiting = false, offline = false;
        ArrayList<Result> done = null;
        final int[] order = order();
        // with another translator to fall back on, don't wait long for a slow (overloaded) AI model
        final int aiTimeoutMs = order.length > 1 ? aiPatienceMs(todo) : AI_TIMEOUT_MS;
        for (int svc : order) {
            if (offline && svc != SVC_DEVICE) continue; // no internet: only the phone itself can still translate
            if (System.currentTimeMillis() < cooldownUntil[svc]) {
                waiting = true;
                continue;
            }
            try {
                done = translateWith(svc, todo, t, context, aiTimeoutMs);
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
        return get(url, "Google");
    }

    private static String get(String url, String service) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        conn.setRequestProperty("User-Agent", UA);
        try {
            if (conn.getResponseCode() != 200) throw HttpError.of(service, conn);
            return readAll(conn);
        } finally {
            conn.disconnect();
        }
    }

    /** The service's own explanation of an error (e.g. "model not found"), shortened. */
    private static String errorDetail(HttpURLConnection conn) {
        try {
            java.io.InputStream in = conn.getErrorStream();
            if (in == null) return null;
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0 && out.size() < 16384) out.write(buf, 0, n);
            in.close();
            String body = out.toString("UTF-8").trim();
            String msg = null;
            if (body.startsWith("{")) {
                JSONObject j = new JSONObject(body);
                Object e = j.opt("error");
                if (e instanceof JSONObject) msg = ((JSONObject) e).optString("message", null);
                else if (e instanceof String) msg = (String) e;
                if (msg == null) msg = j.optString("message", null);
                if (msg == null) msg = j.optString("detail", null);
            } else if (body.startsWith("[")) {
                JSONArray a = new JSONArray(body);
                if (a.length() > 0 && a.get(0) instanceof JSONObject) {
                    JSONObject e = ((JSONObject) a.get(0)).optJSONObject("error");
                    if (e != null) msg = e.optString("message", null);
                }
            }
            if (msg == null && body.length() > 0 && !body.startsWith("<")) msg = body;
            if (msg != null && msg.length() > 160) msg = msg.substring(0, 160) + "…";
            return msg;
        } catch (Throwable ignore) {
            return null;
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
        return new Result(sb.toString(), detected, "Google API");
    }

    /** Second Google endpoint (the one Chrome's translate bubble uses). */
    private static final String UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36";

    private static String post(String url, String contentType, String body, String auth, String service) throws IOException {
        return post(url, contentType, body, auth, service, 10000);
    }

    private static String post(String url, String contentType, String body, String auth, String service, int readTimeoutMs) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(readTimeoutMs);
        conn.setDoOutput(true);
        conn.setRequestProperty("User-Agent", UA);
        conn.setRequestProperty("Content-Type", contentType);
        if (auth != null) conn.setRequestProperty("Authorization", auth);
        try {
            conn.getOutputStream().write(body.getBytes("UTF-8"));
            if (conn.getResponseCode() != 200) throw HttpError.of(service, conn);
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


    /** Third Google service: the mobile web page (separate limits from the two APIs above). */
    private static Result googleMobile(String text, String target) throws Exception {
        String url = "https://translate.google.com/m?sl=auto&hl=en&tl=" + enc(target) + "&q=" + enc(text);
        if (url.length() > 7000) throw new IOException("Too long for the mobile page");
        String html = get(url);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("class=\"result-container\">(.*?)</div>", java.util.regex.Pattern.DOTALL).matcher(html);
        if (!m.find()) throw new IOException("Unexpected page from Google");
        String out = android.text.Html.fromHtml(m.group(1)).toString().trim();
        if (out.isEmpty()) throw new IOException("Empty translation");
        return new Result(out, "", "Google web");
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
            if (conn.getResponseCode() != 200) throw HttpError.of("Microsoft Azure", conn);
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
        // key in a header (not the URL), so it can't end up in logs or error messages
        HttpURLConnection conn = (HttpURLConnection) new URL("https://translation.googleapis.com/language/translate/v2").openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(10000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("X-goog-api-key", getSetting("gcloud_key"));
        String body;
        try {
            conn.getOutputStream().write(payload.toString().getBytes("UTF-8"));
            if (conn.getResponseCode() != 200) throw HttpError.of("Google Cloud", conn);
            body = readAll(conn);
        } finally {
            conn.disconnect();
        }
        JSONObject res = new JSONObject(body);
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

    private static final String[] LINGVA_SERVERS = {"https://lingva.ml", "https://lingva.lunar.icu", "https://translate.plausibility.cloud", "https://lingva.garudalinux.org"};
    private static int lingvaIndex;

    /** Lingva: a free front-end for Google Translate. Your own server if set, else the public ones in turn. */
    private static Result lingva(String text, String target) throws Exception {
        String own = getSetting("lingva_url");
        String[] servers = TextUtils.isEmpty(own) ? LINGVA_SERVERS : new String[] {own};
        Exception last = null;
        for (int k = 0; k < servers.length; k++) {
            int i = (lingvaIndex + k) % servers.length;
            try {
                String body = get(trimSlash(servers[i]) + "/api/v1/auto/" + enc(target) + "/" + enc(text).replace("+", "%20"), "Lingva");
                JSONObject res = new JSONObject(body);
                String tr = res.optString("translation", "");
                if (TextUtils.isEmpty(tr)) throw new IOException("Empty translation");
                lingvaIndex = i; // keep using the one that works
                JSONObject info = res.optJSONObject("info");
                return new Result(tr, info != null ? info.optString("detectedSource", "") : "", "Lingva");
            } catch (Exception e) {
                last = e;
            }
        }
        throw last;
    }

    public static final String[][] AI_PRESETS = {
        // kind, name, base URL, suggested model, where to get a key, free?
        {"gemini", "Google Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.5-flash-lite", "https://aistudio.google.com/apikey", "free"},
        {"groq", "Groq (Llama, GPT-OSS)", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile", "https://console.groq.com/keys", "free"},
        {"openrouter", "OpenRouter", "https://openrouter.ai/api/v1", "openrouter/free", "https://openrouter.ai/keys", "free"},
        {"openai", "OpenAI (ChatGPT)", "https://api.openai.com/v1", "gpt-4o-mini", "https://platform.openai.com/api-keys", ""},
        {"anthropic", "Claude (Anthropic)", "https://api.anthropic.com", "claude-haiku-5-5", "https://console.anthropic.com/settings/keys", ""},
        {"custom", "Own server (OpenAI-compatible, e.g. Ollama)", "", "", "", ""},
    };

    /** A few known-good model names per service, shown before the live list loads. */
    public static String[] suggestedModels(String kind) {
        switch (kind == null ? "" : kind) {
            case "gemini": return new String[] {"gemini-3.5-flash-lite", "gemini-3.5-flash"};
            case "groq": return new String[] {"llama-3.3-70b-versatile", "openai/gpt-oss-120b", "openai/gpt-oss-20b", "llama-3.1-8b-instant"};
            case "openrouter": return new String[] {"openrouter/free"};
            case "openai": return new String[] {"gpt-4o-mini", "gpt-4.1-mini"};
            case "anthropic": return new String[] {"claude-haiku-5-5", "claude-sonnet-5-5"};
            default: return new String[0];
        }
    }

    public static String[] aiPreset(String kind) {
        for (String[] p : AI_PRESETS) if (p[0].equals(kind)) return p;
        return null;
    }

    private static String aiBase() {
        String base = getSetting("ai_base");
        if (TextUtils.isEmpty(base)) {
            String[] p = aiPreset(getSetting("ai_kind"));
            if (p != null) base = p[2];
        }
        return TextUtils.isEmpty(base) ? "" : trimSlash(base);
    }

    /** Blocking: the models this key can use, read from the service itself (so new models show up by themselves). */
    public static ArrayList<String> listAiModels() throws Exception {
        final String kind = getSetting("ai_kind");
        final String key = getSetting("ai_key");
        final String base = aiBase();
        if (TextUtils.isEmpty(base)) throw new IOException("No server address set");
        HttpURLConnection conn = (HttpURLConnection) new URL(base + ("anthropic".equals(kind) ? "/v1/models" : "/models")).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(15000);
        if ("anthropic".equals(kind)) {
            conn.setRequestProperty("x-api-key", key);
            conn.setRequestProperty("anthropic-version", "2023-06-01");
        } else if (!TextUtils.isEmpty(key)) {
            conn.setRequestProperty("Authorization", "Bearer " + key);
        }
        String body;
        try {
            if (conn.getResponseCode() != 200) throw HttpError.of("AI model", conn);
            body = readAll(conn);
        } finally {
            conn.disconnect();
        }
        JSONArray data = new JSONObject(body).getJSONArray("data");
        ArrayList<String> out = new ArrayList<>();
        for (int i = 0; i < data.length(); i++) {
            String id = data.getJSONObject(i).optString("id", "");
            if (id.startsWith("models/")) id = id.substring(7);
            String l = id.toLowerCase();
            if (id.isEmpty() || l.contains("embed") || l.contains("tts") || l.contains("whisper") || l.contains("image") || l.contains("vision-only")
                || l.contains("guard") || l.contains("audio") || l.contains("veo") || l.contains("imagen") || l.contains("aqa")) continue;
            if ("openrouter".equals(kind) && !id.endsWith(":free") && !id.equals("openrouter/free")) continue; // only the free ones
            if ("gemini".equals(kind) && !l.startsWith("gemini") && !l.startsWith("gemma")) continue;
            if (!out.contains(id)) out.add(id);
        }
        java.util.Collections.sort(out);
        if ("openrouter".equals(kind) && !out.contains("openrouter/free")) out.add(0, "openrouter/free");
        return out;
    }

    // ---- AI translator style ----

    public static final String[] AI_STYLES = {"casual", "match", "polite"};
    public static final String[] AI_STYLE_NAMES = {"Casual texting", "Match the original", "Polite"};

    public static String getAiStyle() {
        String s = getSetting("ai_style");
        return TextUtils.isEmpty(s) ? "casual" : s;
    }

    public static String aiStyleName(String style) {
        for (int i = 0; i < AI_STYLES.length; i++) if (AI_STYLES[i].equals(style)) return AI_STYLE_NAMES[i];
        return AI_STYLE_NAMES[0];
    }

    /** How many earlier messages of the chat go along as context (0 = none). */
    public static int getAiContext() {
        try {
            String v = getSetting("ai_context");
            return TextUtils.isEmpty(v) ? 10 : Math.max(0, Math.min(30, Integer.parseInt(v)));
        } catch (Exception e) {
            return 10;
        }
    }

    public static void setAiContext(int n) {
        setSetting("ai_context", String.valueOf(n));
    }

    static String aiInstructions(String target, boolean withContext) {
        final String lang = languageName(target) + " (" + target + ")";
        final String style = getAiStyle();
        StringBuilder sb = new StringBuilder();
        sb.append("You translate messages in a private chat (texting between friends, family or a partner). ");
        sb.append("Translate every string in \"translate\" into ").append(lang).append(". ");
        if ("polite".equals(style)) {
            sb.append("Use a friendly but polite register. ");
        } else if ("match".equals(style)) {
            sb.append("Keep exactly the register of the original: casual stays casual, formal stays formal. ");
        } else {
            sb.append("Write it the way a native speaker of that language would text it: casual, natural and short, never stiff or formal. ")
              .append("Use the informal 'you' (tu/du/jij/ты…), everyday words and common chat abbreviations where a native would. ");
        }
        sb.append("Keep the meaning, tone, humour, slang, swearing, emoji, line breaks and punctuation style (no capital letters or full stop added if the original has none). ")
          .append("Translate idioms and slang by meaning, not word for word. Very short messages (\"wyd\", \"omw\", \"np\", \"ngl\") get the natural short equivalent. ")
          .append("Don't translate names, links or @usernames. Don't add explanations, quotes or notes. ");
        if (withContext) {
            sb.append("\"recent_chat\" holds the last messages of this chat, oldest first, for context only (don't translate them): ")
              .append("lines starting with \"Me:\" were written by the phone's owner, the others by the person named. ")
              .append("Use it to understand what short messages refer to, who is speaking, and the right gender and forms of address. ");
        }
        sb.append("If a string already is in ").append(languageName(target)).append(", return it unchanged. ")
          .append("Reply with ONLY a JSON array of strings, same length and order as \"translate\", like [\"…\", \"…\"] (plain strings, not objects): no code fences, no label, no other text.");
        return sb.toString();
    }

    // ---- messages not worth a request ----

    public static boolean skipTrivial() {
        return prefs().getBoolean("skip_trivial", true);
    }

    public static void setSkipTrivial(boolean on) {
        prefs().edit().putBoolean("skip_trivial", on).apply();
    }

    private static final java.util.HashSet<String> TRIVIAL_WORDS = new java.util.HashSet<>(java.util.Arrays.asList(
        "ok", "okay", "okk", "okkk", "k", "kk", "lol", "lmao", "lmfao", "rofl", "haha", "hahaha", "hahahaha", "hehe", "hihi",
        "xd", "xdd", "omg", "wow", "hmm", "hm", "mm", "mhm", "ah", "oh", "uh", "ahh", "ohh", "aww", "yay", "brb", "gg", "ty", "thx", "np"
    ));

    /** Only emoji, punctuation, numbers, a link, or a word like "ok" / "lol" that means the same everywhere. */
    public static boolean isTrivial(String text) {
        if (text == null) return true;
        String t = text.trim();
        if (t.isEmpty()) return true;
        if (t.matches("(?i)https?://\\S+")) return true;
        StringBuilder letters = new StringBuilder();
        for (int i = 0; i < t.length(); ) {
            int cp = t.codePointAt(i);
            if (Character.isLetter(cp)) letters.appendCodePoint(Character.toLowerCase(cp));
            else if (!Character.isWhitespace(cp) && letters.length() > 0 && letters.charAt(letters.length() - 1) != ' ') letters.append(' ');
            else if (Character.isWhitespace(cp) && letters.length() > 0 && letters.charAt(letters.length() - 1) != ' ') letters.append(' ');
            i += Character.charCount(cp);
        }
        String words = letters.toString().trim();
        if (words.isEmpty()) return true; // emoji, numbers, punctuation
        for (String w : words.split(" ")) {
            if (w.isEmpty()) continue;
            String squashed = w.replaceAll("(.)\\1{2,}", "$1$1"); // "okkkkk" → "okk", "hahahaaa" stays close enough
            if (!TRIVIAL_WORDS.contains(w) && !TRIVIAL_WORDS.contains(squashed) && !w.matches("(ha|he|hi|ja|xa){2,}h?")) return false;
        }
        return true;
    }

    // ---- chat context: the open chat tells us its recent messages ----

    private static final HashMap<Long, java.lang.ref.WeakReference<org.telegram.ui.ChatActivity>> openChats = new HashMap<>();

    /** Called by an open chat (UI thread). */
    public static void registerChat(long dialogId, org.telegram.ui.ChatActivity chat) {
        if (chat == null) openChats.remove(dialogId);
        else openChats.put(dialogId, new java.lang.ref.WeakReference<>(chat));
    }

    public static void unregisterChat(long dialogId, org.telegram.ui.ChatActivity chat) {
        java.lang.ref.WeakReference<org.telegram.ui.ChatActivity> ref = openChats.get(dialogId);
        if (ref != null && (ref.get() == null || ref.get() == chat)) openChats.remove(dialogId);
    }

    /**
     * UI thread. The last messages of this chat as "Me: …" / "Name: …" lines, oldest first, leaving out the
     * texts being translated. Null when context is off, the AI translator isn't in use, or the chat isn't open.
     */
    public static ArrayList<String> contextFor(long dialogId, java.util.Collection<String> leaveOut) {
        try {
            final int max = getAiContext();
            if (max <= 0 || !isUsable(SVC_AI)) return null;
            java.lang.ref.WeakReference<org.telegram.ui.ChatActivity> ref = openChats.get(dialogId);
            org.telegram.ui.ChatActivity chat = ref == null ? null : ref.get();
            if (chat == null || chat.messages == null) return null;
            ArrayList<String> lines = new ArrayList<>();
            for (int i = 0; i < chat.messages.size() && lines.size() < max; i++) { // newest first
                MessageObject m = chat.messages.get(i);
                if (m == null || m.messageOwner == null || TextUtils.isEmpty(m.messageOwner.message)) continue;
                String text = m.messageOwner.message;
                if (leaveOut != null && leaveOut.contains(text)) continue;
                if (text.length() > 300) text = text.substring(0, 300) + "…";
                String who;
                if (m.isOutOwner()) {
                    who = "Me";
                } else {
                    TLGen_User u = MessagesController.getInstance(m.currentAccount).getUser(m.getSenderId());
                    who = u != null && !TextUtils.isEmpty(u.first_name) ? u.first_name : "Them";
                }
                lines.add(who + ": " + text.replace('\n', ' '));
            }
            java.util.Collections.reverse(lines);
            return lines.isEmpty() ? null : lines;
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    // AI models can take a while (thinking, long batches)
    private static final int AI_TIMEOUT_MS = 60_000;

    /** How long to wait for the AI before the next translator takes over: 8 s for a short message, up to 30 s for long batches. */
    static int aiPatienceMs(ArrayList<String> texts) {
        int chars = 0;
        for (String s : texts) chars += s.length();
        return Math.min(30_000, 8_000 + Math.max(0, chars - 300) * 10);
    }

    /** Models that turned out to refuse "minimal" thinking (until the app restarts). */
    private static final java.util.Set<String> noMinimalThinking = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The least thinking a Gemini model supports; it can't be switched off completely. */
    static String geminiEffort(String model) {
        final boolean minimal = model.contains("flash-lite") || model.startsWith("gemini-3-flash")
            || model.startsWith("gemini-3.5-flash") || model.startsWith("gemini-3.6-flash");
        return minimal && !noMinimalThinking.contains(model) ? "minimal" : "low";
    }

    /** An AI model translates the whole batch as a JSON array, with the recent chat as context. */
    private static ArrayList<Result> ai(ArrayList<String> texts, String target, ArrayList<String> context, int timeoutMs) throws Exception {
        final String kind = getSetting("ai_kind");
        String model = getSetting("ai_model");
        if ("gemini".equals(kind) && model.startsWith("gemini-2.")) {
            // Google now limits the 2.x models to accounts that already used them (new keys get 404)
            model = "gemini-3.5-flash-lite";
            setSetting("ai_model", model);
        }
        final String key = getSetting("ai_key");
        String base = aiBase();
        if (TextUtils.isEmpty(base)) throw new IOException("No server address set for the AI model");
        JSONArray in = new JSONArray();
        for (String t : texts) in.put(t);
        final String instructions = aiInstructions(target, context != null && !context.isEmpty());
        final String userContent;
        if (context != null && !context.isEmpty()) {
            JSONArray chat = new JSONArray();
            for (String c : context) chat.put(c);
            userContent = new JSONObject().put("recent_chat", chat).put("translate", in).toString();
        } else {
            userContent = new JSONObject().put("translate", in).toString();
        }
        String reply;
        if ("anthropic".equals(kind)) {
            JSONObject payload = new JSONObject()
                .put("model", model)
                .put("max_tokens", 4096)
                .put("system", instructions)
                .put("messages", new JSONArray().put(new JSONObject().put("role", "user").put("content", userContent)));
            HttpURLConnection conn = (HttpURLConnection) new URL(base + "/v1/messages").openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(timeoutMs);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("x-api-key", key);
            conn.setRequestProperty("anthropic-version", "2023-06-01");
            try {
                conn.getOutputStream().write(payload.toString().getBytes("UTF-8"));
                if (conn.getResponseCode() != 200) throw HttpError.of("Claude", conn);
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
                .put("messages", new JSONArray()
                    .put(new JSONObject().put("role", "system").put("content", instructions))
                    .put(new JSONObject().put("role", "user").put("content", userContent)));
            final boolean gemini = "gemini".equals(kind);
            if (gemini) {
                payload.put("reasoning_effort", geminiEffort(model));
            } else {
                payload.put("temperature", 0);
            }
            final String url = base + "/chat/completions", auth = TextUtils.isEmpty(key) ? null : "Bearer " + key;
            String answer;
            try {
                answer = post(url, "application/json", payload.toString(), auth, "AI model", timeoutMs);
            } catch (HttpError e) {
                if (e.code != 400 || !gemini || !"minimal".equals(payload.optString("reasoning_effort"))) throw e;
                // this model may not know "minimal": ask once more with "low", and remember it if that works
                payload.put("reasoning_effort", "low");
                answer = post(url, "application/json", payload.toString(), auth, "AI model", timeoutMs);
                noMinimalThinking.add(model);
            }
            JSONObject res = new JSONObject(answer);
            reply = res.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content");
        }
        reply = reply.replaceAll("(?s)<think>.*?</think>", ""); // some open models write their reasoning first
        JSONArray outArr = parseAiList(reply, texts.size());
        ArrayList<Result> out = new ArrayList<>();
        String name = model;
        for (String[] p : AI_PRESETS) if (p[0].equals(kind) && !"custom".equals(kind)) name = p[1] + " · " + model;
        if ("custom".equals(kind)) name = "AI · " + model;
        for (int i = 0; i < outArr.length(); i++) out.add(new Result(outArr.getString(i), "", name));
        return out;
    }

    /**
     * Finds the list of translations in a model's answer, however it was wrapped: ```json fences,
     * "[json …]", an object like {"translations": […]}, text around it, or a list inside a list.
     */
    static JSONArray parseAiList(String reply, int expected) throws IOException {
        String r = reply.replace("```json", "").replace("```JSON", "").replace("```", "").trim();
        JSONArray best = null;
        for (int a = r.indexOf('['); a >= 0; a = r.indexOf('[', a + 1)) {
            for (int b = r.lastIndexOf(']'); b > a; b = r.lastIndexOf(']', b - 1)) {
                JSONArray arr;
                try {
                    arr = new JSONArray(r.substring(a, b + 1));
                } catch (Exception e) {
                    continue;
                }
                if (arr.length() == 1 && arr.opt(0) instanceof JSONArray) arr = (JSONArray) arr.opt(0); // [[…]]
                arr = unwrapItems(arr);
                if (allStrings(arr)) {
                    if (arr.length() == expected) return arr;
                    if (best == null) best = arr;
                }
            }
        }
        int o = r.indexOf('{'), c = r.lastIndexOf('}');
        if (o >= 0 && c > o) {
            try {
                JSONObject obj = new JSONObject(r.substring(o, c + 1));
                for (java.util.Iterator<String> it = obj.keys(); it.hasNext(); ) {
                    JSONArray arr = obj.optJSONArray(it.next());
                    if (arr != null) arr = unwrapItems(arr);
                    if (arr != null && allStrings(arr) && arr.length() == expected) return arr;
                }
            } catch (Exception ignore) {}
        }
        if (best != null) throw new IOException("The AI model returned " + best.length() + " translations for " + expected + " messages");
        throw new IOException("The AI model didn't answer with a list of translations");
    }

    /** [{"ru": "…"}] or ["{\"text\": \"…\"}"] → ["…"]: some models put each translation in a little object. */
    private static JSONArray unwrapItems(JSONArray arr) {
        JSONArray out = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            Object o = arr.opt(i);
            if (o instanceof String && ((String) o).trim().startsWith("{") && ((String) o).trim().endsWith("}")) {
                try {
                    o = new JSONObject(((String) o).trim());
                } catch (Exception ignore) {}
            }
            if (o instanceof JSONObject) {
                JSONObject j = (JSONObject) o;
                String v = null;
                for (String k : new String[] {"translation", "translated", "text", "t", "output"}) {
                    if (j.opt(k) instanceof String) {
                        v = j.optString(k);
                        break;
                    }
                }
                if (v == null) {
                    for (java.util.Iterator<String> it = j.keys(); it.hasNext(); ) {
                        Object val = j.opt(it.next());
                        if (val instanceof String) v = (String) val; // last string value: {"original": …, "ru": …}
                    }
                }
                if (v == null) return arr;
                out.put(v);
            } else {
                out.put(o);
            }
        }
        return out;
    }

    private static boolean allStrings(JSONArray arr) {
        for (int i = 0; i < arr.length(); i++) if (!(arr.opt(i) instanceof String)) return false;
        return true;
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

    // ---- "which translator did this" label under each message ----

    public static boolean showLabels() {
        return prefs().getBoolean("show_labels", true);
    }

    public static void setShowLabels(boolean on) {
        prefs().edit().putBoolean("show_labels", on).apply();
    }

    /** Short name for the bubble: "OpenAI · gpt-4o-mini" → "OpenAI", "On this phone" → "offline". */
    public static String shortLabel(String provider) {
        if (TextUtils.isEmpty(provider)) return null;
        String p = provider;
        int dot = p.indexOf(" · ");
        if (dot > 0) p = p.substring(0, dot);
        if (p.startsWith("Claude")) p = "Claude";
        else if (p.contains("Gemini")) p = "Gemini";
        else if (p.startsWith("Groq")) p = "Groq";
        else if (p.startsWith("OpenAI")) p = "OpenAI";
        else if (p.equals("On this phone")) p = "offline";
        else if (p.startsWith("Other")) p = "AI";
        return p;
    }

    // Your own messages: what was sent (the translation) → which translator made it. Kept small, on disk.
    private static final int SENT_MAX = 1000;
    private static java.util.LinkedHashMap<String, String> sent;

    private static SharedPreferences sentPrefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("witse_sent", Context.MODE_PRIVATE);
    }

    private static synchronized java.util.LinkedHashMap<String, String> sent() {
        if (sent != null) return sent;
        sent = new java.util.LinkedHashMap<String, String>(64, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                return size() > SENT_MAX;
            }
        };
        try {
            String raw = sentPrefs().getString("list", null);
            if (raw != null) {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONArray e = arr.getJSONArray(i);
                    sent.put(e.getString(0), e.getString(1));
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return sent;
    }

    private static String sentKey(String text) {
        return text == null ? "" : text.trim();
    }

    /** Remember which translator produced a message you're about to send. */
    public static void rememberSent(String sentText, String provider) {
        if (TextUtils.isEmpty(sentText) || TextUtils.isEmpty(provider)) return;
        final String json;
        synchronized (WitseTranslate.class) {
            sent().put(sentKey(sentText), provider);
            JSONArray arr = new JSONArray();
            for (Map.Entry<String, String> e : sent().entrySet()) arr.put(new JSONArray().put(e.getKey()).put(e.getValue()));
            json = arr.toString();
        }
        sentPrefs().edit().putString("list", json).apply();
    }

    /**
     * The label to show in a message bubble ("DeepL", "Google", …), or null when the message
     * wasn't translated by us (or labels are off).
     */
    public static String labelFor(MessageObject m) {
        if (m == null || m.messageOwner == null || !showLabels()) return null;
        try {
            if (m.translated && !m.summarized && !TextUtils.isEmpty(m.messageOwner.translatedToLanguage)) {
                // their message, translated on screen: the cache knows who did it
                String src = m.messageOwner.voiceTranscriptionOpen ? m.messageOwner.voiceTranscription : m.messageOwner.message;
                if (TextUtils.isEmpty(src)) return null;
                Result r = cacheGet(cacheKey(src, m.messageOwner.translatedToLanguage));
                return r == null ? null : shortLabel(r.provider);
            }
            if (m.isOutOwner() && !TextUtils.isEmpty(m.messageOwner.message)) {
                String p;
                synchronized (WitseTranslate.class) {
                    p = sent().get(sentKey(m.messageOwner.message));
                }
                return shortLabel(p);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        return null;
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
                        rememberSent(r.text, r.provider);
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
        labels.add((current == null ? "✓ " : "") + "Off — send what I type");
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
