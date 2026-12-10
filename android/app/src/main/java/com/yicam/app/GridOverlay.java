package com.yicam.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

/** Rule-of-thirds grid over the live view (4:3 picture centred in the view). */
public class GridOverlay extends View {
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

    public GridOverlay(Context c, AttributeSet a) {
        super(c, a);
        p.setColor(0x80ffffff);
        p.setStrokeWidth(c.getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        float ph = Math.min(h, w * 3 / 4), pw = ph * 4 / 3;      // the 4:3 frame
        float x0 = (w - pw) / 2, y0 = (h - ph) / 2;
        for (int i = 1; i <= 2; i++) {
            c.drawLine(x0 + pw * i / 3, y0, x0 + pw * i / 3, y0 + ph, p);
            c.drawLine(x0, y0 + ph * i / 3, x0 + pw, y0 + ph * i / 3, p);
        }
    }
}
