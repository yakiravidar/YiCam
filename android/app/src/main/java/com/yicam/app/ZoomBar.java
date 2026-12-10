package com.yicam.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/** Vertical zoom indicator: shows where the lens is and where it is heading; drag or tap to set a target. */
public class ZoomBar extends View {
    interface Listener { void onTarget(int z, boolean done); }

    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint(Paint.ANTI_ALIAS_FLAG),
            knob = new Paint(Paint.ANTI_ALIAS_FLAG), goal = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int max = 201, pos, target = -1;
    private Listener listener;
    private final float d;

    public ZoomBar(Context c, AttributeSet a) {
        super(c, a);
        d = c.getResources().getDisplayMetrics().density;
        track.setColor(0x55ffffff);
        fill.setColor(0xcc2dd4bf);
        knob.setColor(0xffffffff);
        goal.setColor(0xfff5a524);
        goal.setStrokeWidth(3 * d);
    }

    void setListener(Listener l) { listener = l; }

    void set(int pos, int target, int max) {
        this.pos = pos;
        this.target = target;
        this.max = Math.max(1, max);
        invalidate();
    }

    private float yOf(int z) {
        float top = 8 * d, bottom = getHeight() - 8 * d;
        return bottom - (bottom - top) * z / max;
    }

    @Override
    protected void onDraw(Canvas c) {
        float cx = getWidth() / 2f, w = 6 * d;
        c.drawRoundRect(new RectF(cx - w / 2, yOf(max), cx + w / 2, yOf(0)), w, w, track);
        c.drawRoundRect(new RectF(cx - w / 2, yOf(pos), cx + w / 2, yOf(0)), w, w, fill);
        if (target >= 0 && target != pos) c.drawLine(cx - 10 * d, yOf(target), cx + 10 * d, yOf(target), goal);
        c.drawCircle(cx, yOf(pos), 8 * d, knob);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float top = 8 * d, bottom = getHeight() - 8 * d;
        int z = Math.round(max * (bottom - Math.max(top, Math.min(bottom, e.getY()))) / (bottom - top));
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
            getParent().requestDisallowInterceptTouchEvent(true);
            target = z;
            invalidate();
            if (listener != null) listener.onTarget(z, false);
            return true;
        }
        if (a == MotionEvent.ACTION_UP) {
            if (listener != null) listener.onTarget(z, true);
            return true;
        }
        return super.onTouchEvent(e);
    }
}
