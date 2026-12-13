package com.jhonju.ps3netsrv.app.components;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

import androidx.core.content.ContextCompat;

import com.jhonju.ps3netsrv.R;

import java.text.NumberFormat;
import java.util.Collections;
import java.util.List;

/** Throughput samples for one NETISO mount, in chronological order. */
public final class BenchmarkGraphView extends View {
    private static final double REFERENCE_MBPS = 72;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path trace = new Path();
    private final Path area = new Path();
    private final float density;
    private final DashPathEffect dashes;
    private final NumberFormat tickFormat = NumberFormat.getIntegerInstance();
    private List<Double> samples = Collections.emptyList();

    public BenchmarkGraphView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = getResources().getDisplayMetrics().density;
        dashes = new DashPathEffect(new float[]{5 * density, 4 * density}, 0);
        paint.setTextSize(11 * getResources().getDisplayMetrics().scaledDensity);
        paint.setTextAlign(Paint.Align.RIGHT);
    }

    public void setSamples(List<Double> samples) {
        if (this.samples.equals(samples)) return;
        this.samples = samples;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        double peak = 100;
        for (double sample : samples) peak = Math.max(peak, sample * 1.08);
        double interval = 50;
        while (peak > 4 * interval) interval *= 2;
        double scale = Math.ceil(peak / interval) * interval;

        String topLabel = tickFormat.format(scale);
        float left = paint.measureText(topLabel) + 7 * density;
        float right = getWidth() - 2 * density;
        float top = paint.getTextSize();
        float bottom = getHeight() - paint.getTextSize() / 2;
        if (left >= right || top >= bottom) return;

        for (double tick = 0; tick <= scale; tick += interval) {
            float y = plotY(tick, scale, top, bottom);
            paint.setStrokeWidth(density);
            setColor(R.color.benchmarkGrid);
            canvas.drawLine(left, y, right, y, paint);
            setColor(R.color.benchmarkAxis);
            canvas.drawText(tickFormat.format(tick), left - 6 * density,
                    y - (paint.ascent() + paint.descent()) / 2, paint);
        }

        int last = samples.size() - 1;
        if (last > 0) {
            trace.rewind();
            trace.moveTo(left, plotY(samples.get(0), scale, top, bottom));
            float step = (right - left) / last;
            for (int i = 1; i <= last; i++) {
                trace.lineTo(left + i * step, plotY(samples.get(i), scale, top, bottom));
            }
            area.set(trace);
            area.lineTo(right, bottom);
            area.lineTo(left, bottom);
            area.close();
            setColor(R.color.benchmarkFill);
            canvas.drawPath(area, paint);
        }

        float referenceY = plotY(REFERENCE_MBPS, scale, top, bottom);
        paint.setStrokeWidth(2 * density);
        paint.setPathEffect(dashes);
        setColor(R.color.benchmarkReference);
        canvas.drawLine(left, referenceY, right, referenceY, paint);
        paint.setPathEffect(null);

        setColor(R.color.benchmarkLine);
        if (last > 0) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeJoin(Paint.Join.ROUND);
            canvas.drawPath(trace, paint);
            paint.setStyle(Paint.Style.FILL);
        } else if (last == 0) {
            canvas.drawCircle(right - 2 * density, plotY(samples.get(0), scale, top, bottom),
                    2 * density, paint);
        }
    }

    private static float plotY(double rate, double scale, float top, float bottom) {
        return bottom - (float) (rate / scale) * (bottom - top);
    }

    private void setColor(int resource) {
        paint.setColor(ContextCompat.getColor(getContext(), resource));
    }
}
