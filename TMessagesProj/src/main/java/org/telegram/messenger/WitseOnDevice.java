package org.telegram.messenger;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.common.model.DownloadConditions;
import com.google.mlkit.nl.languageid.LanguageIdentification;
import com.google.mlkit.nl.languageid.LanguageIdentifier;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.concurrent.TimeUnit;

/**
 * Offline translation with Google ML Kit (the models of Google Translate's offline mode). Never rate-limited;
 * each language is downloaded once (about 30 MB) the first time it's needed.
 */
public class WitseOnDevice {

    private static final HashMap<String, Translator> translators = new HashMap<>();
    private static LanguageIdentifier identifier;

    private static String mlCode(String code) {
        if (code == null) return null;
        String c = code.toLowerCase().replace('_', '-');
        if (c.startsWith("zh")) return TranslateLanguage.CHINESE;
        if (c.equals("iw")) c = "he";
        if (c.equals("nb") || c.equals("nn")) c = "no";
        int dash = c.indexOf('-');
        if (dash > 0) c = c.substring(0, dash);
        return TranslateLanguage.fromLanguageTag(c);
    }

    private static synchronized Translator translator(String from, String to) {
        String key = from + ">" + to;
        Translator t = translators.get(key);
        if (t == null) {
            t = Translation.getClient(new TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(to).build());
            translators.put(key, t);
        }
        return t;
    }

    private static synchronized LanguageIdentifier identifier() {
        if (identifier == null) identifier = LanguageIdentification.getClient();
        return identifier;
    }

    /** Blocking; call it off the main thread. */
    public static ArrayList<WitseTranslate.Result> translate(ArrayList<String> texts, String target) throws Exception {
        final String to = mlCode(target);
        if (to == null) throw new WitseTranslate.UnsupportedLanguage("Offline translation");
        ArrayList<WitseTranslate.Result> out = new ArrayList<>();
        for (String text : texts) {
            String detected = Tasks.await(identifier().identifyLanguage(text), 10, TimeUnit.SECONDS);
            if (detected == null || "und".equals(detected)) {
                out.add(new WitseTranslate.Result(text, "", "On this phone"));
                continue;
            }
            String from = mlCode(detected);
            if (from == null) throw new WitseTranslate.UnsupportedLanguage("Offline translation");
            if (from.equals(to)) {
                out.add(new WitseTranslate.Result(text, detected, "On this phone"));
                continue;
            }
            Translator tr = translator(from, to);
            Tasks.await(tr.downloadModelIfNeeded(new DownloadConditions.Builder().build()), 5, TimeUnit.MINUTES);
            String result = Tasks.await(tr.translate(text), 60, TimeUnit.SECONDS);
            if (result == null) throw new IOException("Empty translation");
            out.add(new WitseTranslate.Result(result, detected, "On this phone"));
        }
        return out;
    }
}
