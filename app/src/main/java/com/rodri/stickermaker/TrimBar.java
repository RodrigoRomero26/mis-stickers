package com.rodri.stickermaker;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/**
 * Línea de tiempo con miniaturas y dos manijas (inicio y fin). Se arrastra cada manija,
 * o el centro de la selección para mover el tramo entero. Avisa mientras se arrastra
 * para mostrar el cuadro exacto donde corta.
 */
final class TrimBar extends View {
    static final int START = 0, END = 1, MOVE = 2;

    interface Listener {
        /** which: START, END o MOVE. dragging: false al soltar. */
        void onTrim(int startMs, int endMs, int which, boolean dragging);
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final float handleW, touchSlop, radius;
    private Bitmap[] thumbs = new Bitmap[0];
    private int durationMs = 1, minMs = 500, maxMs = 10_000;
    private int startMs = 0, endMs = 1;
    private int dragging = -1;
    private float downX;
    private int downStart, downEnd;
    private Listener listener;

    TrimBar(Context c) {
        super(c);
        handleW = Ui.dp(c, 14);
        touchSlop = Ui.dp(c, 28);
        radius = Ui.dp(c, 6);
        setMinimumHeight(Ui.dp(c, 64));
    }

    void setListener(Listener l) {
        listener = l;
    }

    void setup(int durationMs, int maxMs, int startMs, int endMs) {
        this.durationMs = Math.max(1, durationMs);
        this.maxMs = Math.max(1, Math.min(maxMs, this.durationMs));
        this.minMs = Math.min(500, this.durationMs);
        this.startMs = Math.max(0, startMs);
        this.endMs = Math.min(this.durationMs, Math.max(this.startMs + minMs, endMs));
        if (this.endMs - this.startMs > this.maxMs) this.endMs = this.startMs + this.maxMs;
        invalidate();
    }

    void setThumbs(Bitmap[] t) {
        thumbs = t;
        invalidate();
    }

    int startMs() {
        return startMs;
    }

    int endMs() {
        return endMs;
    }

    @Override
    protected void onMeasure(int w, int h) {
        setMeasuredDimension(MeasureSpec.getSize(w), resolveSize(Ui.dp(getContext(), 64), h));
    }

    private float left() {
        return handleW;
    }

    private float width() {
        return Math.max(1, getWidth() - 2 * handleW);
    }

    private float xOf(int ms) {
        return left() + width() * ms / durationMs;
    }

    private int msOf(float x) {
        return Math.round((x - left()) / width() * durationMs);
    }

    @Override
    protected void onDraw(Canvas c) {
        float l = left(), w = width(), h = getHeight();
        float top = Ui.dp(getContext(), 4), bottom = h - Ui.dp(getContext(), 4);
        // Miniaturas
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xFF2A2F2D);
        c.drawRect(l, top, l + w, bottom, paint);
        if (thumbs.length > 0) {
            float tw = w / thumbs.length;
            for (int i = 0; i < thumbs.length; i++) {
                Bitmap b = thumbs[i];
                if (b == null) continue;
                // recorte centrado para llenar la celda
                float cellAspect = tw / (bottom - top);
                float bAspect = (float) b.getWidth() / b.getHeight();
                android.graphics.Rect src;
                if (bAspect > cellAspect) {
                    int sw = Math.round(b.getHeight() * cellAspect);
                    src = new android.graphics.Rect((b.getWidth() - sw) / 2, 0, (b.getWidth() + sw) / 2, b.getHeight());
                } else {
                    int sh = Math.round(b.getWidth() / cellAspect);
                    src = new android.graphics.Rect(0, (b.getHeight() - sh) / 2, b.getWidth(), (b.getHeight() + sh) / 2);
                }
                c.drawBitmap(b, src, new RectF(l + i * tw, top, l + (i + 1) * tw, bottom), paint);
            }
        }
        float xs = xOf(startMs), xe = xOf(endMs);
        // Fuera de la selección: oscurecido
        paint.setColor(0xB0000000);
        c.drawRect(l, top, xs, bottom, paint);
        c.drawRect(xe, top, l + w, bottom, paint);
        // Marco de la selección
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Ui.dp(getContext(), 3));
        paint.setColor(0xFF25D366);
        c.drawRect(xs, top, xe, bottom, paint);
        // Manijas
        paint.setStyle(Paint.Style.FILL);
        c.drawRoundRect(new RectF(xs - handleW, 0, xs, h), radius, radius, paint);
        c.drawRoundRect(new RectF(xe, 0, xe + handleW, h), radius, radius, paint);
        paint.setColor(0xFFFFFFFF);
        float gh = h / 4;
        c.drawRect(xs - handleW / 2 - 1.5f, h / 2 - gh / 2, xs - handleW / 2 + 1.5f, h / 2 + gh / 2, paint);
        c.drawRect(xe + handleW / 2 - 1.5f, h / 2 - gh / 2, xe + handleW / 2 + 1.5f, h / 2 + gh / 2, paint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                float xs = xOf(startMs) - handleW / 2, xe = xOf(endMs) + handleW / 2;
                float ds = Math.abs(x - xs), de = Math.abs(x - xe);
                if (Math.min(ds, de) <= touchSlop) dragging = ds <= de ? START : END;
                else if (x > xs && x < xe) dragging = MOVE;
                else dragging = x < xs ? START : END; // tocar afuera acerca la manija más cercana
                downX = x;
                downStart = startMs;
                downEnd = endMs;
                getParent().requestDisallowInterceptTouchEvent(true); // que el scroll no robe el gesto
                apply(x);
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                if (dragging >= 0) apply(x);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragging >= 0 && listener != null) listener.onTrim(startMs, endMs, dragging, false);
                dragging = -1;
                getParent().requestDisallowInterceptTouchEvent(false);
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }

    private void apply(float x) {
        if (dragging == START) {
            int s = Math.max(0, Math.min(msOf(x + handleW / 2), endMs - minMs));
            if (endMs - s > maxMs) endMs = s + maxMs; // la otra manija acompaña
            startMs = s;
        } else if (dragging == END) {
            int en = Math.min(durationMs, Math.max(msOf(x - handleW / 2), startMs + minMs));
            if (en - startMs > maxMs) startMs = en - maxMs;
            endMs = en;
        } else if (dragging == MOVE) {
            int len = downEnd - downStart;
            int s = downStart + Math.round((x - downX) / width() * durationMs);
            s = Math.max(0, Math.min(durationMs - len, s));
            startMs = s;
            endMs = s + len;
        }
        invalidate();
        if (listener != null) listener.onTrim(startMs, endMs, dragging, true);
    }
}
