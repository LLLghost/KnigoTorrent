package ru.knigotor;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;

final class Appearance {
    static final int SYSTEM = 0;
    static final int LIGHT = 1;
    static final int DARK = 2;

    private static final String PREFERENCES = "library";
    private static final String KEY = "theme";

    final boolean dark;
    final int theme;
    final int palette;
    final int background;
    final int card;
    final int ink;
    final int muted;
    final int accent;
    final int soft;
    final int error;
    final int outline;
    final int surfaceOutline;
    final int buttonInk;
    final int ripple;
    final int buttonRipple;
    final int raised;
    final int heroStart;
    final int heroEnd;
    final int heroInk = 0xfff7f8ed;
    final int heroMuted;
    final int heroLine;
    final int rating;

    private static final int[] PALETTE_NAMES = {R.string.appearance_pine, R.string.appearance_lilac,
            R.string.appearance_amber};
    static final int PALETTE_COUNT = PALETTE_NAMES.length;

    static String paletteName(int palette) {
        return UiLanguage.text(PALETTE_NAMES[palette >= 0 && palette < PALETTE_COUNT ? palette : 0]);
    }

    private Appearance(Context context, boolean dark, int palette) {
        this.dark = dark;
        this.palette = palette;
        if (palette == 1) {
            theme = dark ? R.style.AppThemeDarkLilac : R.style.AppThemeLightLilac;
            background = dark ? 0xff1c1821 : 0xfffff7ff;
            card = dark ? 0xff2a2232 : 0xfff3e9f7;
            ink = dark ? 0xfff0e9f4 : 0xff281f30;
            muted = dark ? 0xffc9bcd1 : 0xff5c4d64;
            accent = dark ? 0xffe8c7fa : 0xff744995;
            soft = dark ? 0xff513860 : 0xffecdafb;
            outline = dark ? 0xff8e7b96 : 0xff84738c;
            surfaceOutline = dark ? 0xff514458 : 0xffd3c2d9;
            buttonInk = dark ? 0xff3b2351 : 0xffffffff;
            raised = dark ? 0xff382c43 : 0xffeddeef;
            heroStart = 0xff4d385b;
            heroEnd = 0xff302739;
            heroMuted = 0xffe2d3e8;
            heroLine = 0xff786482;
        } else if (palette == 2) {
            theme = dark ? R.style.AppThemeDarkAmber : R.style.AppThemeLightAmber;
            background = dark ? 0xff1d1b16 : 0xfffffbf0;
            card = dark ? 0xff2b281f : 0xfff3eddc;
            ink = dark ? 0xfff0eee4 : 0xff251f11;
            muted = dark ? 0xffc6c0ae : 0xff5c513b;
            accent = dark ? 0xfff0d28e : 0xff785617;
            soft = dark ? 0xff574727 : 0xfff0dfb0;
            outline = dark ? 0xff938563 : 0xff85754e;
            surfaceOutline = dark ? 0xff514a38 : 0xffd9ccab;
            buttonInk = dark ? 0xff463413 : 0xffffffff;
            raised = dark ? 0xff393324 : 0xffede0bc;
            heroStart = 0xff554738;
            heroEnd = 0xff332d24;
            heroMuted = 0xffeee1bc;
            heroLine = 0xff7b6d50;
        } else {
            theme = dark ? R.style.AppThemeDark : R.style.AppThemeLight;
            background = context.getColor(dark ? R.color.dark_background : R.color.light_background);
            card = context.getColor(dark ? R.color.dark_card : R.color.light_card);
            ink = context.getColor(dark ? R.color.dark_ink : R.color.light_ink);
            muted = context.getColor(dark ? R.color.dark_muted : R.color.light_muted);
            accent = context.getColor(dark ? R.color.dark_accent : R.color.light_accent);
            soft = context.getColor(dark ? R.color.dark_soft : R.color.light_soft);
            outline = context.getColor(dark ? R.color.dark_outline : R.color.light_outline);
            surfaceOutline = context.getColor(dark ? R.color.dark_surface_outline : R.color.light_surface_outline);
            buttonInk = context.getColor(dark ? R.color.dark_button_ink : R.color.light_button_ink);
            raised = dark ? 0xff2d3930 : 0xffdce7d8;
            heroStart = 0xff2a4841;
            heroEnd = 0xff29352e;
            heroMuted = 0xffd3e4d4;
            heroLine = 0xff506a56;
        }
        rating = dark ? 0xffeeca84 : 0xff81530d;
        error = context.getColor(dark ? R.color.dark_error : R.color.light_error);
        ripple = (accent & 0x00ffffff) | 0x2c000000;
        buttonRipple = (buttonInk & 0x00ffffff) | 0x33000000;
    }

    static Appearance resolve(Context context) {
        int preference = preference(context);
        int nightMode = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        boolean dark = preference == DARK || (preference == SYSTEM && nightMode == Configuration.UI_MODE_NIGHT_YES);
        return new Appearance(context, dark, palette(context));
    }

    static int preference(Context context) {
        int value = preferences(context).getInt(KEY, SYSTEM);
        return value == LIGHT || value == DARK ? value : SYSTEM;
    }

    static void setPreference(Context context, int value) {
        if (value < SYSTEM || value > DARK) throw new IllegalArgumentException("Unknown theme preference " + value);
        preferences(context).edit().putInt(KEY, value).apply();
    }

    static int palette(Context context) {
        int saved = preferences(context).getInt("palette", 0);
        return saved >= 0 && saved < PALETTE_COUNT ? saved : 0;
    }

    static void setPalette(Context context, int value) {
        if (value < 0 || value >= PALETTE_COUNT) throw new IllegalArgumentException(UiLanguage.text(R.string.appearance_unknown_palette));
        preferences(context).edit().putInt("palette", value).apply();
    }

    int themeResource() {
        return theme;
    }

    static Typeface serif() {
        return Typeface.create("serif", Typeface.NORMAL);
    }

    GradientDrawable hero(float radius, int strokeWidth) {
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{heroStart, heroEnd});
        background.setCornerRadius(radius);
        background.setStroke(strokeWidth, heroLine);
        return background;
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }
}
