package org.telegram.ui;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.WitseTranslate;
import org.telegram.messenger.WitseUI;
import org.telegram.messenger.WitseUpdate;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;
import java.util.Locale;

/** TransGram's own settings: colours, backgrounds, chat look, interface and translation. */
public class TransGramSettingsActivity extends UniversalFragment {

    private static final int ID_COLOR_OUT = 1, ID_COLOR_IN = 2, ID_COLOR_ACCENT = 3, ID_COLOR_LINKS = 4;
    private static final int ID_WALLPAPER = 10, ID_THEMES = 11, ID_NIGHT = 12;
    private static final int ID_COMPACT = 20, ID_BIG_EMOJI = 21, ID_BOLD_FONT = 22, ID_SECONDS = 23;
    private static final int ID_HIDE_STORIES = 30, ID_HIDE_PREMIUM = 31, ID_HIDE_PHONE = 32;
    private static final int ID_PRIMARY = 40, ID_VOICE_LANG = 41, ID_FALLBACKS = 42, ID_SETUP = 43, ID_TEST = 44, ID_CLEAR_CACHE = 45, ID_LABELS = 46, ID_AI = 47;
    private static final int ID_RESET = 50, ID_UPDATE = 51, ID_SHAPES = 52;

    private static final int[] PALETTE = {
        0xFFE53935, 0xFFD81B60, 0xFF8E24AA, 0xFF5E35B1, 0xFF3949AB, 0xFF1E88E5,
        0xFF039BE5, 0xFF00ACC1, 0xFF00897B, 0xFF43A047, 0xFF7CB342, 0xFFC0CA33,
        0xFFFDD835, 0xFFFFB300, 0xFFFB8C00, 0xFFF4511E, 0xFF6D4C41, 0xFF546E7A,
        0xFF212121, 0xFF424242, 0xFFFFFFFF, 0xFFFFCDD2, 0xFFC8E6C9, 0xFFBBDEFB,
    };

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public View createView(Context context) {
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
        return "TransGram";
    }

    private static String colorValue(int which) {
        int c = WitseUI.getColor(which);
        return c == 0 ? "Theme" : String.format(Locale.US, "#%06X", c & 0xFFFFFF);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (WitseUpdate.BUILD > 0) {
            final int newer = WitseUpdate.availableBuild();
            items.add(UItem.asHeader("Updates"));
            items.add(UItem.asButton(ID_UPDATE, R.drawable.msg_download, newer > 0 ? "Update to build " + newer : "Check for updates", "Build " + WitseUpdate.BUILD));
            items.add(UItem.asShadow(null));
        }

        items.add(UItem.asHeader("Colors"));
        items.add(UItem.asButton(ID_COLOR_OUT, R.drawable.msg_palette, "My message bubbles", colorValue(WitseUI.COLOR_OUT_BUBBLE)));
        items.add(UItem.asButton(ID_COLOR_IN, R.drawable.msg_palette, "Their message bubbles", colorValue(WitseUI.COLOR_IN_BUBBLE)));
        items.add(UItem.asButton(ID_COLOR_ACCENT, R.drawable.msg_colors, "Accent: buttons, badges, switches", colorValue(WitseUI.COLOR_ACCENT)));
        items.add(UItem.asButton(ID_COLOR_LINKS, R.drawable.msg_colors, "Links in messages", colorValue(WitseUI.COLOR_LINKS)));
        items.add(UItem.asShadow("Applied on top of any theme, in light and dark mode. Text colour in bubbles adjusts automatically so it stays readable. A theme set for a single chat takes priority."));

        items.add(UItem.asHeader("Backgrounds & themes"));
        items.add(UItem.asButton(ID_WALLPAPER, R.drawable.msg_background, "Chat background"));
        items.add(UItem.asButton(ID_THEMES, R.drawable.msg_theme, "Themes, text size & app icon"));
        items.add(UItem.asButton(ID_NIGHT, R.drawable.msg_theme, "Automatic night mode"));
        items.add(UItem.asShadow("Backgrounds can be a photo from your gallery, a colour, a gradient or a pattern, with blur and motion. All app icons are unlocked."));

        items.add(UItem.asHeader("Bubble roundness"));
        items.add(UItem.asIntSlideView(1, 0, SharedConfig.bubbleRadius, 22, val -> val == 0 ? "Square" : val + "", this::setBubbleRadius));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Chat look"));
        items.add(UItem.asCheck(ID_COMPACT, LocaleController.getString(R.string.CompactMode)).setChecked(SharedConfig.compactMode));
        items.add(UItem.asCheck(ID_BIG_EMOJI, "Big emoji when sent alone").setChecked(SharedConfig.allowBigEmoji));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            items.add(UItem.asCheck(ID_BOLD_FONT, "Use the system font for bold text").setChecked(SharedConfig.useSystemBoldFont));
        }
        items.add(UItem.asCheck(ID_SECONDS, "Show seconds in message times").setChecked(WitseUI.showSeconds()));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Video messages"));
        items.add(UItem.asButton(ID_SHAPES, R.drawable.msg_info, "Shapes and two cameras", shapesAllowed() ? "Available" : "Not enabled by Telegram"));
        items.add(UItem.asShadow(null));

        items.add(UItem.asHeader("Interface"));
        items.add(UItem.asCheck(ID_HIDE_STORIES, "Hide stories above the chat list").setChecked(WitseUI.hideStories()));
        items.add(UItem.asCheck(ID_HIDE_PREMIUM, "Hide Premium, Stars, Business and gifts in Settings").setChecked(WitseUI.hidePremium()));
        items.add(UItem.asCheck(ID_HIDE_PHONE, "Hide my phone number in Settings").setChecked(WitseUI.hidePhone()));
        items.add(UItem.asShadow("Handy for screenshots. Some changes show after you go back to the chat list."));

        items.add(UItem.asHeader("Translation"));
        final int primary = WitseTranslate.getPrimary();
        items.add(UItem.asButton(ID_PRIMARY, R.drawable.msg_translate, "Main translator", primary < 0 ? "None set up" : WitseTranslate.serviceName(primary)));
        int on = 0;
        for (int svc : WitseTranslate.getOrder()) if (WitseTranslate.isUsable(svc)) on++;
        items.add(UItem.asButton(ID_FALLBACKS, R.drawable.msg_translate, "Translator order & fallbacks", on + " on" + (WitseTranslate.isDefaultOrder() ? "" : ", custom order")));
        final boolean aiOn = WitseTranslate.isUsable(WitseTranslate.SVC_AI);
        items.add(UItem.asButton(ID_AI, R.drawable.msg_translate, "AI translator (chat context, casual)", aiOn ? WitseTranslate.getSetting("ai_model") : "Set up, free"));
        items.add(UItem.asCheck(ID_LABELS, "Show which translator was used in each message").setChecked(WitseTranslate.showLabels()));
        items.add(UItem.asButton(ID_SETUP, R.drawable.msg_translate, "Keys & servers"));
        items.add(UItem.asButton(ID_TEST, R.drawable.msg_translate, "Test all translators"));
        items.add(UItem.asButton(ID_CLEAR_CACHE, R.drawable.msg_translate, "Clear saved translations"));
        final String voiceLang = WitseTranslate.getVoiceLang();
        items.add(UItem.asButton(ID_VOICE_LANG, R.drawable.msg_translate, "Voice message text also in", voiceLang == null ? "Off" : WitseTranslate.languageName(voiceLang)));
        items.add(UItem.asShadow("Translators are tried from the top of the order down: when one refuses or fails, the next one takes over. One that refuses is skipped for a while. The name of the one that translated a message is shown next to its time. Voice: while you record, the live text is also shown in the language above. Per chat: ⋮ → Translate my messages…"));

        items.add(UItem.asButton(ID_RESET, "Reset TransGram personalization").red());
        items.add(UItem.asShadow(null));
    }

    private void setBubbleRadius(int size) {
        if (size == SharedConfig.bubbleRadius) return;
        SharedConfig.bubbleRadius = size;
        MessagesController.getGlobalMainSettings().edit().putInt("bubbleRadius", size).apply();
        Theme.applyChatTheme(false, false);
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        switch (item.id) {
            case ID_COLOR_OUT: pickColor(WitseUI.COLOR_OUT_BUBBLE, "My message bubbles"); return;
            case ID_COLOR_IN: pickColor(WitseUI.COLOR_IN_BUBBLE, "Their message bubbles"); return;
            case ID_COLOR_ACCENT: pickColor(WitseUI.COLOR_ACCENT, "Accent colour"); return;
            case ID_COLOR_LINKS: pickColor(WitseUI.COLOR_LINKS, "Link colour"); return;
            case ID_WALLPAPER: presentFragment(new WallpapersListActivity(WallpapersListActivity.TYPE_ALL)); return;
            case ID_THEMES: presentFragment(new ThemeActivity(ThemeActivity.THEME_TYPE_BASIC)); return;
            case ID_NIGHT: presentFragment(new ThemeActivity(ThemeActivity.THEME_TYPE_NIGHT)); return;
            case ID_COMPACT:
                SharedConfig.toggleCompactMode();
                Theme.applyChatTheme(false, false);
                break;
            case ID_BIG_EMOJI:
                SharedConfig.toggleBigEmoji();
                break;
            case ID_BOLD_FONT:
                SharedConfig.toggleUseSystemBoldFont();
                BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Restart TransGram to apply the font everywhere").show();
                break;
            case ID_SECONDS:
                WitseUI.setBool("show_seconds", !WitseUI.showSeconds());
                LocaleController.getInstance().recreateFormatters();
                break;
            case ID_HIDE_STORIES:
                WitseUI.setBool("hide_stories", !WitseUI.hideStories());
                break;
            case ID_HIDE_PREMIUM:
                WitseUI.setBool("hide_premium", !WitseUI.hidePremium());
                break;
            case ID_HIDE_PHONE:
                WitseUI.setBool("hide_phone", !WitseUI.hidePhone());
                break;
            case ID_LABELS:
                WitseTranslate.setShowLabels(!WitseTranslate.showLabels());
                BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Reopen a chat to see the change").show();
                break;
            case ID_AI: presentFragment(new WitseAiSettingsActivity()); return;
            case ID_PRIMARY: pickPrimary(); return;
            case ID_FALLBACKS: editOrder(); return;
            case ID_SETUP: pickSetup(null); return;
            case ID_TEST: testAll(); return;
            case ID_CLEAR_CACHE:
                Utilities.globalQueue.postRunnable(() -> {
                    final int n = WitseTranslate.cacheSize();
                    WitseTranslate.clearCache();
                    AndroidUtilities.runOnUIThread(() -> BulletinFactory.of(this).createSimpleBulletin(R.raw.info, n + " saved translations deleted").show());
                });
                return;
            case ID_VOICE_LANG:
                pickVoiceLanguage();
                return;
            case ID_SHAPES:
                BulletinFactory.of(this).createSimpleBulletin(R.raw.info, shapesAllowed() ? "Start a video message and lock it: the shape button is next to stop." : "Telegram switches these on for each account.").show();
                return;
            case ID_UPDATE:
                checkUpdate();
                return;
            case ID_RESET:
                confirmReset();
                return;
            default:
                return;
        }
        listView.adapter.update(true);
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (listView != null) listView.adapter.update(false); // DeepL key may have changed
    }

    // ---- updates ----

    /** Telegram's own switch for this account, see InstantCameraView2.updatePlainRound. */
    private boolean shapesAllowed() {
        return getMessagesController().config.roundVideoEffectsEnabled.get();
    }

    private void checkUpdate() {
        if (WitseUpdate.isDownloading()) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Downloading the update…").show();
            return;
        }
        WitseUpdate.check(result -> {
            if (getParentActivity() == null || listView == null) return;
            refresh();
            if (result == WitseUpdate.AVAILABLE) {
                WitseUpdate.showPopup(getParentActivity());
            } else if (result == WitseUpdate.UP_TO_DATE) {
                BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "You have the latest build").show();
            } else {
                BulletinFactory.of(this).createSimpleBulletin(R.raw.error, "Couldn't check for updates. Try again later.").show();
            }
        });
    }

    // ---- translators ----

    private void refresh() {
        if (listView != null) listView.adapter.update(true);
    }

    private void pickPrimary() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        final int current = WitseTranslate.getPrimary();
        final int[] order = WitseTranslate.getOrder();
        final ArrayList<CharSequence> labels = new ArrayList<>();
        for (int svc : order) {
            labels.add((svc == current ? "✓ " : "") + WitseTranslate.serviceName(svc) + (WitseTranslate.isConfigured(svc) ? "" : "  (needs setup)"));
        }
        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle("Main translator");
        b.setMessage("The one you pick goes to the top of the translator order; the rest stay behind it as fallbacks. Free, no key: the Google ones, Lingva and offline on this phone. With your own key: DeepL, Microsoft Azure, Google Cloud and AI models.");
        b.setItems(labels.toArray(new CharSequence[0]), (d, which) -> {
            final int svc = order[which];
            if (WitseTranslate.isConfigured(svc)) {
                WitseTranslate.setPrimary(svc);
                refresh();
            } else {
                setup(svc, () -> {
                    if (WitseTranslate.isConfigured(svc)) WitseTranslate.setPrimary(svc);
                    refresh();
                });
            }
        });
        b.setNeutralButton("Edit order…", (d, w) -> editOrder());
        showDialog(b.create());
    }

    /** The priority list: ▲ ▼ to move a translator, tap its name to switch it on or off (or set it up). */
    private void editOrder() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        final LinearLayout rows = new LinearLayout(activity);
        rows.setOrientation(LinearLayout.VERTICAL);
        final AlertDialog[] dialog = new AlertDialog[1];
        final Runnable[] fill = new Runnable[1];
        fill[0] = () -> {
            rows.removeAllViews();
            final int[] order = WitseTranslate.getOrder();
            final int textColor = Theme.getColor(Theme.key_dialogTextBlack, getResourceProvider());
            final int greyColor = Theme.getColor(Theme.key_dialogTextGray3, getResourceProvider());
            final int accent = Theme.getColor(Theme.key_dialogTextBlue2, getResourceProvider());
            int rank = 0;
            for (int i = 0; i < order.length; i++) {
                final int svc = order[i];
                final int pos = i;
                final boolean usable = WitseTranslate.isUsable(svc);
                final boolean configured = WitseTranslate.isConfigured(svc);

                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);

                android.widget.TextView name = new android.widget.TextView(activity);
                name.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 15);
                name.setTextColor(usable ? textColor : greyColor);
                String prefix = usable ? (++rank) + ".  " : "–  ";
                String state = !configured ? "  · tap to set up" : usable ? "" : "  · off";
                name.setText(prefix + WitseTranslate.serviceName(svc) + state);
                name.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(12), AndroidUtilities.dp(8), AndroidUtilities.dp(12));
                name.setBackground(Theme.getSelectorDrawable(false));
                name.setOnClickListener(v -> {
                    if (!configured) {
                        if (dialog[0] != null) dialog[0].dismiss();
                        setup(svc, () -> {
                            if (WitseTranslate.isConfigured(svc)) WitseTranslate.setEnabled(svc, true);
                            refresh();
                            editOrder(); // back to the list
                        });
                        return;
                    }
                    WitseTranslate.setEnabled(svc, !WitseTranslate.isEnabled(svc));
                    refresh();
                    fill[0].run();
                });
                row.addView(name, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

                row.addView(arrow(activity, "▲", pos > 0, accent, () -> {
                    WitseTranslate.move(svc, pos - 1);
                    refresh();
                    fill[0].run();
                }), LayoutHelper.createLinear(44, 44));
                row.addView(arrow(activity, "▼", pos < order.length - 1, accent, () -> {
                    WitseTranslate.move(svc, pos + 1);
                    refresh();
                    fill[0].run();
                }), LayoutHelper.createLinear(44, 44, 0, 0, 12, 0));

                rows.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            }
        };
        fill[0].run();

        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle("Translator order");
        b.setMessage("Tried from the top down. If one fails or refuses, the next one in the list takes over. Tap a name to switch it on or off; ▲ ▼ to move it.");
        b.setView(rows);
        b.setPositiveButton("Done", null);
        b.setNeutralButton("Reset order", (d, w) -> {
            WitseTranslate.resetOrder();
            refresh();
        });
        dialog[0] = b.create();
        showDialog(dialog[0]);
    }

    private android.widget.TextView arrow(Activity activity, String symbol, boolean enabled, int color, Runnable onClick) {
        android.widget.TextView t = new android.widget.TextView(activity);
        t.setText(symbol);
        t.setGravity(Gravity.CENTER);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 16);
        t.setTextColor(color);
        t.setAlpha(enabled ? 1f : 0.25f);
        t.setEnabled(enabled);
        if (enabled) {
            t.setBackground(Theme.createSelectorDrawable(Theme.multAlpha(color, 0.15f), Theme.RIPPLE_MASK_CIRCLE_20DP));
            t.setOnClickListener(v -> onClick.run());
        }
        return t;
    }

    private static final int[] SETUP_SVCS = {
        WitseTranslate.SVC_DEEPL, WitseTranslate.SVC_AZURE, WitseTranslate.SVC_GCLOUD,
        WitseTranslate.SVC_AI, WitseTranslate.SVC_LIBRE, WitseTranslate.SVC_LINGVA
    };

    private void pickSetup(Runnable after) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        final ArrayList<CharSequence> labels = new ArrayList<>();
        for (int svc : SETUP_SVCS) {
            labels.add(WitseTranslate.serviceName(svc) + (WitseTranslate.isConfigured(svc) ? "  ✓ set up" : ""));
        }
        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle("Keys & servers");
        b.setItems(labels.toArray(new CharSequence[0]), (d, which) -> setup(SETUP_SVCS[which], this::refresh));
        showDialog(b.create());
    }

    private void setup(int svc, Runnable after) {
        switch (svc) {
            case WitseTranslate.SVC_DEEPL:
                fields("DeepL", "Free key at deepl.com/pro-api (ends in :fx). 500,000 characters a month.",
                    new String[] {"deepl_key"}, new String[] {"API key"}, after);
                break;
            case WitseTranslate.SVC_AZURE:
                fields("Microsoft Azure Translator", "Create a free (F0) Translator resource at portal.azure.com, then copy Key 1 and its region.",
                    new String[] {"azure_key", "azure_region"}, new String[] {"Key", "Region, e.g. westeurope (empty if global)"}, after);
                break;
            case WitseTranslate.SVC_GCLOUD:
                fields("Google Cloud Translation", "API key from console.cloud.google.com with the Cloud Translation API enabled.",
                    new String[] {"gcloud_key"}, new String[] {"API key"}, after);
                break;
            case WitseTranslate.SVC_LIBRE:
                fields("LibreTranslate", "The address of a LibreTranslate server, for example one you run in Docker on your NAS (https://…:5000). Key only if the server asks for one.",
                    new String[] {"libre_url", "libre_key"}, new String[] {"Server, e.g. https://translate.example.com", "Key (optional)"}, after);
                break;
            case WitseTranslate.SVC_LINGVA:
                fields("Lingva", "A Lingva server (free Google Translate front-end). Leave empty for lingva.ml.",
                    new String[] {"lingva_url"}, new String[] {"Server, e.g. https://lingva.ml"}, after);
                break;
            case WitseTranslate.SVC_AI:
                presentFragment(new WitseAiSettingsActivity());
                break;
            default:
                if (after != null) after.run();
        }
    }

    private void fields(String title, String message, String[] keys, String[] hints, Runnable after) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        final EditText[] edits = new EditText[keys.length];
        for (int i = 0; i < keys.length; i++) {
            EditText e = new EditText(activity);
            e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            e.setSingleLine(true);
            e.setHint(hints[i]);
            e.setText(WitseTranslate.getSetting(keys[i]));
            e.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, getResourceProvider()));
            e.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, getResourceProvider()));
            box.addView(e, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 24, i == 0 ? 4 : 8, 24, 0));
            edits[i] = e;
        }
        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle(title);
        b.setMessage(message);
        b.setView(box);
        b.setPositiveButton("Save", (d, w) -> {
            for (int i = 0; i < keys.length; i++) WitseTranslate.setSetting(keys[i], edits[i].getText().toString());
            if (after != null) after.run();
        });
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(b.create());
    }

    private void testAll() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        final String target = WitseTranslate.getVoiceLang() != null ? WitseTranslate.getVoiceLang() : "es";
        final String sample = "Good morning! Shall we meet at the station at six?";
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "Testing every translator that's set up…").show();
        new Thread(() -> {
            final StringBuilder sb = new StringBuilder();
            sb.append("\"").append(sample).append("\" → ").append(WitseTranslate.languageName(target)).append("\n\n");
            for (int svc : WitseTranslate.getOrder()) {
                if (!WitseTranslate.isConfigured(svc)) continue;
                final ArrayList<String> one = new ArrayList<>();
                one.add(sample);
                final long start = System.currentTimeMillis();
                try {
                    String r = WitseTranslate.translateWith(svc, one, target).get(0).text;
                    sb.append("✓ ").append(WitseTranslate.serviceName(svc)).append(" (").append(System.currentTimeMillis() - start).append(" ms)")
                        .append(WitseTranslate.isEnabled(svc) ? "" : " [off]").append("\n").append(r).append("\n\n");
                } catch (Exception e) {
                    sb.append("✗ ").append(WitseTranslate.serviceName(svc)).append(WitseTranslate.isEnabled(svc) ? "" : " [off]").append("\n")
                        .append(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()).append("\n\n");
                }
            }
            WitseTranslate.resetCooldowns();
            AndroidUtilities.runOnUIThread(() -> {
                Activity a = getParentActivity();
                if (a == null) return;
                AlertDialog.Builder b = new AlertDialog.Builder(a, getResourceProvider());
                b.setTitle("Translator test");
                b.setMessage(sb.toString().trim());
                b.setPositiveButton("OK", null);
                showDialog(b.create());
            });
        }).start();
    }

    private void pickVoiceLanguage() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        final String current = WitseTranslate.getVoiceLang();
        final java.util.LinkedHashSet<String> codes = new java.util.LinkedHashSet<>();
        codes.add("ru");
        for (org.telegram.messenger.TranslateController.Language l : org.telegram.messenger.TranslateController.getSuggestedLanguages(null)) codes.add(l.code);
        for (org.telegram.messenger.TranslateController.Language l : org.telegram.messenger.TranslateController.getLanguages()) codes.add(l.code);
        final ArrayList<String> values = new ArrayList<>();
        final ArrayList<CharSequence> labels = new ArrayList<>();
        values.add(null);
        labels.add((current == null ? "✓ " : "") + "Off");
        for (String c : codes) {
            values.add(c);
            labels.add((c.equals(current) ? "✓ " : "") + WitseTranslate.languageName(c));
        }
        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle("Voice message text also in");
        b.setItems(labels.toArray(new CharSequence[0]), (d, which) -> {
            WitseTranslate.setVoiceLang(values.get(which));
            listView.adapter.update(true);
        });
        showDialog(b.create());
    }

    private void confirmReset() {
        Activity activity = getParentActivity();
        if (activity == null) return;
        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle("Reset personalization?");
        b.setMessage("Colours and interface switches on this page go back to normal. Your theme, background and translation settings stay.");
        b.setPositiveButton("Reset", (d, w) -> {
            WitseUI.resetAll();
            listView.adapter.update(true);
        });
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        showDialog(b.create());
    }

    private void pickColor(int which, String title) {
        Activity activity = getParentActivity();
        if (activity == null) return;
        final AlertDialog[] dialog = new AlertDialog[1];

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(8), AndroidUtilities.dp(20), 0);

        final int current = WitseUI.getColor(which);
        final int perRow = 6;
        LinearLayout row = null;
        for (int i = 0; i < PALETTE.length; i++) {
            if (i % perRow == 0) {
                row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER);
                root.addView(row, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
            }
            final int color = PALETTE[i];
            View swatch = new View(activity);
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(color);
            boolean selected = (current | 0xFF000000) == color && current != 0;
            circle.setStroke(AndroidUtilities.dp(selected ? 3 : 1), selected ? Theme.getColor(Theme.key_dialogTextBlack, getResourceProvider()) : 0x33000000);
            swatch.setBackground(circle);
            swatch.setOnClickListener(v -> {
                WitseUI.setColor(which, color);
                if (dialog[0] != null) dialog[0].dismiss();
                listView.adapter.update(true);
            });
            row.addView(swatch, LayoutHelper.createLinear(36, 36, 1f, Gravity.CENTER, 4, 0, 4, 0));
        }

        final EditText hex = new EditText(activity);
        hex.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hex.setHint("Custom: #RRGGBB");
        hex.setSingleLine(true);
        if (current != 0) hex.setText(String.format(Locale.US, "#%06X", current & 0xFFFFFF));
        hex.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, getResourceProvider()));
        hex.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, getResourceProvider()));
        root.addView(hex, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 0));

        AlertDialog.Builder b = new AlertDialog.Builder(activity, getResourceProvider());
        b.setTitle(title);
        b.setView(root);
        b.setPositiveButton("Use custom", (d, w) -> {
            String s = hex.getText().toString().trim();
            if (!s.startsWith("#")) s = "#" + s;
            try {
                int c = Color.parseColor(s) | 0xFF000000;
                WitseUI.setColor(which, c);
                listView.adapter.update(true);
            } catch (Exception e) {
                BulletinFactory.of(this).createSimpleBulletin(R.raw.error, "That's not a colour. Use a format like #3390EC").show();
            }
        });
        b.setNeutralButton("Theme default", (d, w) -> {
            WitseUI.setColor(which, 0);
            listView.adapter.update(true);
        });
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        dialog[0] = b.create();
        showDialog(dialog[0]);
    }
}
