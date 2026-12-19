package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.WitseTranslate;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;

/** TransGram → AI translator: pick a service (free ones first), paste a key, pick a model, set the style. */
public class WitseAiSettingsActivity extends UniversalFragment {

    private static final int ID_ON = 1, ID_SERVICE = 2, ID_GET_KEY = 3, ID_KEY = 4, ID_MODEL = 5, ID_SERVER = 6, ID_POSITION = 7;
    private static final int ID_STYLE = 10, ID_CONTEXT = 11, ID_SKIP = 12, ID_TEST = 13;

    private static final int[] CONTEXT_CHOICES = {0, 5, 10, 20};

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public View createView(Context context) {
        if (TextUtils.isEmpty(WitseTranslate.getSetting("ai_kind"))) switchService(WitseTranslate.AI_PRESETS[0]); // Gemini until chosen otherwise
        setHasOwnBackground(true);
        fragmentView = super.createView(context);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        return fragmentView;
    }

    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    protected CharSequence getTitle() {
        return "AI translator";
    }

    private static String kind() {
        String k = WitseTranslate.getSetting("ai_kind");
        return TextUtils.isEmpty(k) ? "gemini" : k;
    }

    private static String[] preset() {
        String[] p = WitseTranslate.aiPreset(kind());
        return p != null ? p : WitseTranslate.AI_PRESETS[0];
    }

    private static String ordinal(int n) {
        int m = n % 100;
        if (m >= 11 && m <= 13) return n + "th";
        switch (n % 10) {
            case 1: return n + "st";
            case 2: return n + "nd";
            case 3: return n + "rd";
            default: return n + "th";
        }
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        final String[] p = preset();
        final boolean custom = "custom".equals(p[0]);
        final boolean free = "free".equals(p[5]);
        final boolean configured = WitseTranslate.isConfigured(WitseTranslate.SVC_AI);

        items.add(UItem.asHeader("Service"));
        items.add(UItem.asCheck(ID_ON, "Use the AI translator").setChecked(configured && WitseTranslate.isEnabled(WitseTranslate.SVC_AI)));
        items.add(UItem.asButton(ID_SERVICE, R.drawable.msg_translate, "Service", p[1] + (free ? " · free" : "")));
        if (!TextUtils.isEmpty(p[4])) {
            items.add(UItem.asButton(ID_GET_KEY, R.drawable.msg_link, free ? "Get a free key" : "Get an API key", p[4].replaceFirst("https://", "")));
        }
        final String key = WitseTranslate.getSetting("ai_key");
        items.add(UItem.asButton(ID_KEY, R.drawable.msg_permissions, "API key", TextUtils.isEmpty(key) ? (custom ? "None (optional)" : "Not set, tap to paste") : "…" + key.substring(Math.max(0, key.length() - 4))));
        final String model = WitseTranslate.getSetting("ai_model");
        items.add(UItem.asButton(ID_MODEL, R.drawable.msg_customize, "Model", TextUtils.isEmpty(model) ? "Choose" : model));
        if (custom) {
            final String base = WitseTranslate.getSetting("ai_base");
            items.add(UItem.asButton(ID_SERVER, R.drawable.msg_link, "Server address", TextUtils.isEmpty(base) ? "Not set" : base));
        }
        final int[] order = WitseTranslate.getOrder();
        int pos = 0, usable = 0;
        for (int svc : order) {
            if (!WitseTranslate.isUsable(svc)) continue;
            usable++;
            if (svc == WitseTranslate.SVC_AI) pos = usable;
        }
        items.add(UItem.asButton(ID_POSITION, R.drawable.msg_reorder, "Place in translator order", pos == 0 ? "Not used" : pos == 1 ? "1st, tried first" : ordinal(pos) + " of " + usable));
        items.add(UItem.asShadow(free
            ? "Free: make a key with your Google (Gemini), Groq or OpenRouter account, no card needed. Free keys have a daily limit; when it's reached, the next translator in the order takes over. On free plans the service may use what you send to improve its models, so don't use it for chats you want to keep private."
            : "Paid per use with your own account. When it fails, the next translator in the order takes over."));

        items.add(UItem.asHeader("How it translates"));
        items.add(UItem.asButton(ID_STYLE, R.drawable.msg_edit, "Style", WitseTranslate.aiStyleName(WitseTranslate.getAiStyle())));
        final int ctx = WitseTranslate.getAiContext();
        items.add(UItem.asButton(ID_CONTEXT, R.drawable.msg_discussion, "Chat context", ctx == 0 ? "Off" : "Last " + ctx + " messages"));
        items.add(UItem.asCheck(ID_SKIP, "Leave emoji, “ok” and “lol” as they are").setChecked(WitseTranslate.skipTrivial()));
        items.add(UItem.asButton(ID_TEST, R.drawable.msg_translate, "Try it on a sample chat"));
        items.add(UItem.asShadow("Chat context: the last messages of the open chat go along with each translation, so short replies like “same”, “wyd” or “that one?” are understood, and the right “you” and gender are used. Casual texting keeps slang, emoji and lowercase the way a native would text. Emoji-only and “ok/lol” messages aren't sent anywhere (all translators)."));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        switch (item.id) {
            case ID_ON:
                if (!WitseTranslate.isConfigured(WitseTranslate.SVC_AI)) {
                    editKey(true);
                    return;
                }
                WitseTranslate.setEnabled(WitseTranslate.SVC_AI, !WitseTranslate.isEnabled(WitseTranslate.SVC_AI));
                WitseTranslate.resetCooldowns();
                break;
            case ID_SERVICE: pickService(); return;
            case ID_GET_KEY: Browser.openUrl(getParentActivity(), preset()[4]); return;
            case ID_KEY: editKey(false); return;
            case ID_MODEL: pickModel(); return;
            case ID_SERVER:
                field("Server address", "An OpenAI-compatible server, e.g. Ollama on your NAS: http://nas:11434/v1", "ai_base", "http://…/v1", false, this::refresh);
                return;
            case ID_POSITION: pickPosition(); return;
            case ID_STYLE: pickStyle(); return;
            case ID_CONTEXT: pickContext(); return;
            case ID_SKIP:
                WitseTranslate.setSkipTrivial(!WitseTranslate.skipTrivial());
                break;
            case ID_TEST: test(); return;
            default: return;
        }
        refresh();
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    @Override
    public void onResume() {
        super.onResume();
        refresh(); // back from the browser with a key on the clipboard
    }

    private void refresh() {
        if (listView != null) listView.adapter.update(true);
    }

    // ---- service ----

    private void pickService() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        final String current = kind();
        final ArrayList<CharSequence> labels = new ArrayList<>();
        for (String[] p : WitseTranslate.AI_PRESETS) {
            labels.add((p[0].equals(current) ? "✓ " : "") + p[1] + ("free".equals(p[5]) ? "  · free" : ""));
        }
        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle("AI service");
        b.setMessage("Gemini is the best free choice for chat. Groq is very fast. OpenRouter picks among free open models. You can switch any time; each service keeps its own key and model.");
        b.setItems(labels.toArray(new CharSequence[0]), (d, which) -> {
            final String[] p = WitseTranslate.AI_PRESETS[which];
            switchService(p);
            refresh();
            if (TextUtils.isEmpty(WitseTranslate.getSetting("ai_key")) && !"custom".equals(p[0])) editKey(true);
        });
        showDialog(b.create());
    }

    private static void switchService(String[] p) {
        final String old = kind();
        if (old.equals(p[0]) && !TextUtils.isEmpty(WitseTranslate.getSetting("ai_kind"))) return;
        // keep what was set up for the old service
        WitseTranslate.setSetting("ai_key_" + old, WitseTranslate.getSetting("ai_key"));
        WitseTranslate.setSetting("ai_model_" + old, WitseTranslate.getSetting("ai_model"));
        WitseTranslate.setSetting("ai_base_" + old, WitseTranslate.getSetting("ai_base"));
        // and bring back what was set up for the new one
        WitseTranslate.setSetting("ai_kind", p[0]);
        WitseTranslate.setSetting("ai_key", WitseTranslate.getSetting("ai_key_" + p[0]));
        String model = WitseTranslate.getSetting("ai_model_" + p[0]);
        WitseTranslate.setSetting("ai_model", TextUtils.isEmpty(model) ? p[3] : model);
        String base = WitseTranslate.getSetting("ai_base_" + p[0]);
        WitseTranslate.setSetting("ai_base", TextUtils.isEmpty(base) ? p[2] : base);
    }

    private void editKey(boolean thenOffer) {
        if (TextUtils.isEmpty(WitseTranslate.getSetting("ai_kind"))) switchService(preset());
        final String[] p = preset();
        final boolean free = "free".equals(p[5]);
        String msg = TextUtils.isEmpty(p[4]) ? "Only if your server needs one." :
            (free ? "Free, no card: sign in at " : "From ") + p[4].replaceFirst("https://", "") + ", create a key, copy it and paste it here.";
        field(p[1] + " key", msg, "ai_key", "Paste the key", true, () -> {
            if (WitseTranslate.isConfigured(WitseTranslate.SVC_AI)) {
                WitseTranslate.setEnabled(WitseTranslate.SVC_AI, true);
                if (thenOffer && WitseTranslate.getPrimary() != WitseTranslate.SVC_AI) offerMain();
            }
            refresh();
        }, TextUtils.isEmpty(p[4]) ? null : "Open site", () -> Browser.openUrl(getParentActivity(), p[4]));
    }

    private void offerMain() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle("Use AI first?");
        b.setMessage("Put the AI translator at the top of the order? The others stay behind it as fallbacks for when its free limit is reached.");
        b.setPositiveButton("Use AI first", (d, w) -> {
            WitseTranslate.setPrimary(WitseTranslate.SVC_AI);
            refresh();
        });
        b.setNegativeButton("Keep as fallback", null);
        showDialog(b.create());
    }

    // ---- model ----

    private void pickModel() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        final String current = WitseTranslate.getSetting("ai_model");
        final ArrayList<String> values = new ArrayList<>();
        for (String m : WitseTranslate.suggestedModels(kind())) values.add(m);
        if (!TextUtils.isEmpty(current) && !values.contains(current)) values.add(0, current);
        showModelList("Model", values, current, true);
    }

    private void showModelList(String title, ArrayList<String> values, String current, boolean withLoad) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        final ArrayList<CharSequence> labels = new ArrayList<>();
        for (String m : values) labels.add((m.equals(current) ? "✓ " : "") + m);
        final int loadIndex = withLoad ? labels.size() : -1;
        if (withLoad) labels.add("Show all models of " + preset()[1] + "…");
        final int typeIndex = labels.size();
        labels.add("Type a model name…");
        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle(title);
        if (withLoad) b.setMessage("The first one is a good default. Any model your key can use works; smaller “flash/lite/instant” models answer faster.");
        b.setItems(labels.toArray(new CharSequence[0]), (d, which) -> {
            if (which == loadIndex) {
                loadModels();
            } else if (which == typeIndex) {
                field("Model name", "Exactly as the service writes it, e.g. " + preset()[3], "ai_model", "model name", false, this::refresh);
            } else {
                WitseTranslate.setSetting("ai_model", values.get(which));
                refresh();
            }
        });
        showDialog(b.create());
    }

    private void loadModels() {
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Loading the models of " + preset()[1] + "…").show();
        new Thread(() -> {
            ArrayList<String> list = null;
            Exception err = null;
            try {
                list = WitseTranslate.listAiModels();
            } catch (Exception e) {
                err = e;
            }
            final ArrayList<String> fl = list;
            final Exception fe = err;
            AndroidUtilities.runOnUIThread(() -> {
                if (fl == null || fl.isEmpty()) {
                    BulletinFactory.of(this).createSimpleBulletin(R.raw.error, fe != null && fe.getMessage() != null ? "Couldn't load models: " + fe.getMessage() : "No models found. Is the key right?").show();
                    return;
                }
                showModelList("All models (" + fl.size() + ")", fl, WitseTranslate.getSetting("ai_model"), false);
            });
        }).start();
    }

    // ---- order, style, context ----

    private void pickPosition() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle("Place in translator order");
        b.setItems(new CharSequence[] {"First: AI translates, the others are fallbacks", "Last: only when all others fail"}, (d, which) -> {
            if (!WitseTranslate.isConfigured(WitseTranslate.SVC_AI)) {
                editKey(false);
                return;
            }
            WitseTranslate.setEnabled(WitseTranslate.SVC_AI, true);
            WitseTranslate.move(WitseTranslate.SVC_AI, which == 0 ? 0 : Integer.MAX_VALUE);
            refresh();
        });
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(b.create());
    }

    private void pickStyle() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        final String current = WitseTranslate.getAiStyle();
        final String[] explain = {"Like a native texts: informal “you”, slang, short", "Formal stays formal, casual stays casual", "Friendly but polite"};
        final ArrayList<CharSequence> labels = new ArrayList<>();
        for (int i = 0; i < WitseTranslate.AI_STYLES.length; i++) {
            labels.add((WitseTranslate.AI_STYLES[i].equals(current) ? "✓ " : "") + WitseTranslate.AI_STYLE_NAMES[i] + "\n" + explain[i]);
        }
        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle("Style");
        b.setItems(labels.toArray(new CharSequence[0]), (d, which) -> {
            WitseTranslate.setSetting("ai_style", WitseTranslate.AI_STYLES[which]);
            refresh();
        });
        showDialog(b.create());
    }

    private void pickContext() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        final int current = WitseTranslate.getAiContext();
        final ArrayList<CharSequence> labels = new ArrayList<>();
        for (int n : CONTEXT_CHOICES) labels.add((n == current ? "✓ " : "") + (n == 0 ? "Off" : "Last " + n + " messages" + (n == 10 ? " (recommended)" : "")));
        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle("Chat context");
        b.setMessage("How many earlier messages of the chat the AI sees. More context helps short replies but uses a bit more of the free limit. Only sent to the AI translator.");
        b.setItems(labels.toArray(new CharSequence[0]), (d, which) -> {
            WitseTranslate.setAiContext(CONTEXT_CHOICES[which]);
            refresh();
        });
        showDialog(b.create());
    }

    // ---- try it ----

    private void test() {
        if (!WitseTranslate.isConfigured(WitseTranslate.SVC_AI)) {
            editKey(true);
            return;
        }
        final String target = WitseTranslate.getVoiceLang() != null ? WitseTranslate.getVoiceLang() : "es";
        final ArrayList<String> context = new ArrayList<>();
        context.add("Anna: are we still on for tonight?");
        context.add("Me: yeah ofc, 8 at mine?");
        context.add("Anna: perfect, i'll bring snacks");
        final ArrayList<String> texts = new ArrayList<>();
        texts.add("omw, running a bit late tho 😅");
        texts.add("ngl that movie last week was kinda mid");
        texts.add("wanna grab food after?");
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Asking " + preset()[1] + "…").show();
        new Thread(() -> {
            final StringBuilder sb = new StringBuilder();
            final long start = System.currentTimeMillis();
            try {
                ArrayList<WitseTranslate.Result> r = WitseTranslate.translateWith(WitseTranslate.SVC_AI, texts, target,
                    WitseTranslate.getAiContext() > 0 ? context : null);
                sb.append(WitseTranslate.languageName(target)).append(", ").append(WitseTranslate.aiStyleName(WitseTranslate.getAiStyle()).toLowerCase())
                    .append(", ").append(System.currentTimeMillis() - start).append(" ms\n\n");
                for (int i = 0; i < texts.size(); i++) sb.append(texts.get(i)).append("\n→ ").append(r.get(i).text).append("\n\n");
            } catch (Exception e) {
                sb.append("It didn't work:\n").append(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())
                    .append("\n\nCheck the key and the model name. A 429 means the free limit for now is used up.");
            }
            AndroidUtilities.runOnUIThread(() -> {
                Activity a = getParentActivity();
                if (a == null) return;
                AlertDialog.Builder b = new AlertDialog.Builder(a, getResourceProvider());
                b.setTitle("AI translator test");
                b.setMessage(sb.toString().trim());
                b.setPositiveButton("OK", null);
                showDialog(b.create());
            });
        }).start();
    }

    // ---- one text field ----

    private void field(String title, String message, String key, String hint, boolean secret, Runnable after) {
        field(title, message, key, hint, secret, after, null, null);
    }

    private void field(String title, String message, String key, String hint, boolean secret, Runnable after, String neutral, Runnable onNeutral) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        EditText e = new EditText(activity);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        e.setSingleLine(true);
        e.setHint(hint);
        e.setText(WitseTranslate.getSetting(key));
        e.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, getResourceProvider()));
        e.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, getResourceProvider()));
        box.addView(e, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24, 4, 24, 0));
        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle(title);
        b.setMessage(message);
        b.setView(box);
        b.setPositiveButton("Save", (d, w) -> {
            WitseTranslate.setSetting(key, e.getText().toString());
            if (after != null) after.run();
        });
        if (neutral != null) b.setNeutralButton(neutral, (d, w) -> onNeutral.run());
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(b.create());
    }
}
