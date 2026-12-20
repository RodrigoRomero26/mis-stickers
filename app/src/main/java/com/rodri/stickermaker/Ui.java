package com.rodri.stickermaker;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

/** Helpers para armar la interfaz por código (sin XML). */
final class Ui {
    private Ui() {}

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        int p = dp(c, 16);
        l.setPadding(p, p, p, p);
        return l;
    }

    static ScrollView scroll(Context c, View child) {
        ScrollView s = new ScrollView(c);
        s.setFillViewport(true);
        s.addView(child);
        return s;
    }

    static LinearLayout.LayoutParams wide(Context c, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, topDp);
        return lp;
    }

    static TextView text(Context c, CharSequence s, float sp, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(TEXT);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setLayoutParams(wide(c, 8));
        return t;
    }

    // Paleta
    static final int GREEN = 0xFF128C7E;      // principal
    static final int GREEN_DARK = 0xFF075E54; // texto sobre verde claro
    static final int GREEN_SOFT = 0xFFDDF3E6; // fondo de botones secundarios
    static final int CARD = 0xFFFFFFFF;
    static final int TEXT = 0xFF1B2421;
    static final int MUTED = 0xFF5E6B66;

    /** Botón secundario (verde claro). */
    static Button button(Context c, String s, View.OnClickListener l) {
        return styled(c, s, l, GREEN_SOFT, GREEN_DARK);
    }

    /** Botón principal (verde lleno). */
    static Button primary(Context c, String s, View.OnClickListener l) {
        return styled(c, s, l, GREEN, 0xFFFFFFFF);
    }

    private static Button styled(Context c, String s, View.OnClickListener l, int bg, int fg) {
        Button b = new Button(c);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        int[][] states = {{-android.R.attr.state_enabled}, {}};
        b.setTextColor(new android.content.res.ColorStateList(states, new int[]{(fg & 0x00FFFFFF) | 0x80000000, fg}));
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(c, 14));
        shape.setColor(new android.content.res.ColorStateList(states, new int[]{(bg & 0x00FFFFFF) | 0x66000000, bg}));
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(c, 14));
        mask.setColor(0xFFFFFFFF);
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x33000000), shape, mask));
        b.setStateListAnimator(null);
        b.setMinHeight(dp(c, 50));
        int ph = dp(c, 16);
        b.setPadding(ph, 0, ph, 0);
        b.setOnClickListener(l);
        b.setLayoutParams(wide(c, 10));
        return b;
    }

    /** Dos botones lado a lado. */
    static LinearLayout row(Context c, View a, View b) {
        LinearLayout r = new LinearLayout(c);
        r.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams la = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        la.rightMargin = dp(c, 5);
        LinearLayout.LayoutParams lb = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lb.leftMargin = dp(c, 5);
        r.addView(a, la);
        r.addView(b, lb);
        r.setLayoutParams(wide(c, 10));
        return r;
    }

    /** Tarjeta blanca redondeada para agrupar una sección. */
    static LinearLayout card(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        int p = dp(c, 16);
        l.setPadding(p, dp(c, 12), p, dp(c, 14));
        l.setBackground(rounded(c, CARD));
        l.setElevation(dp(c, 1));
        l.setLayoutParams(wide(c, 12));
        return l;
    }

    /** Título chico de sección (en mayúsculas, color apagado). */
    static TextView section(Context c, String s) {
        TextView t = new TextView(c);
        t.setText(s.toUpperCase(java.util.Locale.ROOT));
        t.setTextSize(12);
        t.setLetterSpacing(0.08f);
        t.setTextColor(MUTED);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setLayoutParams(wide(c, 0));
        return t;
    }

    static GradientDrawable rounded(Context c, int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, 16));
        return d;
    }

    static void toast(Context c, String s) {
        Toast.makeText(c, s, Toast.LENGTH_LONG).show();
    }

    static SeekBar.OnSeekBarChangeListener onSeek(Runnable onChange, Runnable onStop) {
        return new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (onChange != null) onChange.run();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (onStop != null) onStop.run();
            }
        };
    }

    static String secs(int ms) {
        return String.format(java.util.Locale.US, "%.1f s", ms / 1000f);
    }
}
