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
import org.telegram.messenger.WitseTranslate;
import org.telegram.messenger.WitseUI;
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
    private static final int ID_DEEPL = 40, ID_VOICE_LANG = 41;
    private static final int ID_RESET = 50;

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

        items.add(UItem.asHeader("Interface"));
        items.add(UItem.asCheck(ID_HIDE_STORIES, "Hide stories above the chat list").setChecked(WitseUI.hideStories()));
        items.add(UItem.asCheck(ID_HIDE_PREMIUM, "Hide Premium, Stars, Business and gifts in Settings").setChecked(WitseUI.hidePremium()));
        items.add(UItem.asCheck(ID_HIDE_PHONE, "Hide my phone number in Settings").setChecked(WitseUI.hidePhone()));
        items.add(UItem.asShadow("Handy for screenshots. Some changes show after you go back to the chat list."));

        items.add(UItem.asHeader("Translation"));
        items.add(UItem.asButton(ID_DEEPL, R.drawable.msg_translate, "DeepL API key", WitseTranslate.hasDeepL() ? "Set" : "Not set — using Google"));
        final String voiceLang = WitseTranslate.getVoiceLang();
        items.add(UItem.asButton(ID_VOICE_LANG, R.drawable.msg_translate, "Voice message text also in", voiceLang == null ? "Off" : WitseTranslate.languageName(voiceLang)));
        items.add(UItem.asShadow("While you record a voice message, the live text of what you say is also shown in this language. Per chat: ⋮ → Translate my messages…"));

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
            case ID_DEEPL:
                WitseTranslate.showDeepLKeyDialog(this);
                break;
            case ID_VOICE_LANG:
                pickVoiceLanguage();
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
