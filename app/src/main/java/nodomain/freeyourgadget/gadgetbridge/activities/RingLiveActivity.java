package nodomain.freeyourgadget.gadgetbridge.activities;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;

import nodomain.freeyourgadget.gadgetbridge.devices.yawell.ring.YawellRingLiveAccel;

/**
 * ColmiAccel v6: live X/Y/Z movement of the ring (curves + 3D cube). Works only while the ring is connected.
 */
public class RingLiveActivity extends AbstractGBActivity {
    private LiveView view;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("Mouvement en direct");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        view = new LiveView(this);
        setContentView(view);
    }

    @Override
    protected void onResume() {
        super.onResume();
        YawellRingLiveAccel.setListener(view::push);
    }

    @Override
    protected void onPause() {
        YawellRingLiveAccel.setListener(null);
        super.onPause();
    }

    private static final class LiveView extends View {
        private static final int N = 300;
        private static final float PER_G = 512f;
        private final float[][] buf = new float[3][N];
        private int head = 0;
        private int count = 0;
        private long lastMs = 0;
        private long sampleCount = 0;
        private float rate = 0f;
        private long rateStartMs = 0;
        private long rateStartCount = 0;
        private float sx, sy, sz;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private static final int[] COL = {0xFFE24B4A, 0xFF1D9E75, 0xFF378ADD};
        private static final String[] NAME = {"X", "Y", "Z"};

        LiveView(Context c) {
            super(c);
            setBackgroundColor(0xFF111111);
        }

        void push(int x, int y, int z) {
            synchronized (this) {
                buf[0][head] = x / PER_G;
                buf[1][head] = y / PER_G;
                buf[2][head] = z / PER_G;
                head = (head + 1) % N;
                if (count < N) count++;
                final float a = 0.2f;
                sx += a * (x / PER_G - sx);
                sy += a * (y / PER_G - sy);
                sz += a * (z / PER_G - sz);
                sampleCount++;
                final long now = System.currentTimeMillis();
                lastMs = now;
                if (rateStartMs == 0) {
                    rateStartMs = now;
                    rateStartCount = sampleCount;
                } else if (now - rateStartMs >= 2000) {
                    rate = (sampleCount - rateStartCount) * 1000f / (now - rateStartMs);
                    rateStartMs = now;
                    rateStartCount = sampleCount;
                }
            }
            postInvalidateOnAnimation();
        }

        @Override
        protected void onDraw(Canvas c) {
            final int w = getWidth();
            final int h = getHeight();
            final float d = getResources().getDisplayMetrics().density;
            final float top = 0f, midY = h * 0.42f;
            p.setStyle(Paint.Style.FILL);
            p.setTextSize(13 * d);
            synchronized (this) {
                final boolean live = lastMs != 0 && System.currentTimeMillis() - lastMs < 3000;
                // curves, +-2 g
                final float cy = (top + midY) / 2f + 6 * d;
                final float amp = (midY - top - 40 * d) / 2f / 2f;
                p.setColor(0xFF444444);
                p.setStrokeWidth(1f);
                c.drawLine(0, cy, w, cy, p);
                c.drawLine(0, cy - amp, w, cy - amp, p);
                c.drawLine(0, cy + amp, w, cy + amp, p);
                p.setColor(0xFF888888);
                c.drawText("+1 g", 4 * d, cy - amp - 2 * d, p);
                c.drawText("-1 g", 4 * d, cy + amp + 14 * d, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2f * d / 1.5f);
                for (int a = 0; a < 3; a++) {
                    path.reset();
                    for (int i = 0; i < count; i++) {
                        final int idx = (head - count + i + N) % N;
                        final float px = (float) i / (N - 1) * w;
                        final float py = cy - buf[a][idx] * amp;
                        if (i == 0) path.moveTo(px, py);
                        else path.lineTo(px, py);
                    }
                    p.setColor(COL[a]);
                    c.drawPath(path, p);
                }
                p.setStyle(Paint.Style.FILL);
                for (int a = 0; a < 3; a++) {
                    p.setColor(COL[a]);
                    c.drawText(NAME[a] + " " + String.format(java.util.Locale.US, "%.2f", a == 0 ? sx : a == 1 ? sy : sz),
                            12 * d + a * 90 * d, top + 20 * d, p);
                }
                p.setColor(live ? 0xFF97C459 : 0xFFEF9F27);
                final String st = live
                        ? String.format(java.util.Locale.US, "en direct, %.0f mesures/s", rate)
                        : "en attente de la bague (connectée ?)";
                c.drawText(st, 12 * d, top + 40 * d, p);

                // 3D cube tilted by the measured gravity vector
                final float roll = (float) Math.atan2(sy, sz);
                final float pitch = (float) Math.atan2(-sx, Math.sqrt((double) sy * sy + (double) sz * sz));
                final float ccx = w / 2f, ccy = midY + (h - midY) / 2f;
                final float s = Math.min(w, h - midY) * 0.22f;
                final float[][] v = new float[8][3];
                for (int i = 0; i < 8; i++) {
                    float x = (i & 1) == 0 ? -1.4f : 1.4f; // ring body: longer on X
                    float y = (i & 2) == 0 ? -1f : 1f;
                    float z = (i & 4) == 0 ? -0.5f : 0.5f;
                    v[i] = rot(x, y, z, roll, pitch);
                }
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2f * d);
                p.setColor(0xFFB3B3B3);
                final int[][] e = {{0, 1}, {2, 3}, {4, 5}, {6, 7}, {0, 2}, {1, 3}, {4, 6}, {5, 7}, {0, 4}, {1, 5}, {2, 6}, {3, 7}};
                for (int[] ed : e) {
                    final float[] a = proj(v[ed[0]], ccx, ccy, s);
                    final float[] b = proj(v[ed[1]], ccx, ccy, s);
                    c.drawLine(a[0], a[1], b[0], b[1], p);
                }
                p.setStrokeWidth(4f * d);
                final float[][] ax = {{2.2f, 0, 0}, {0, 2.0f, 0}, {0, 0, 1.6f}};
                final float[] o = proj(rot(0, 0, 0, roll, pitch), ccx, ccy, s);
                for (int a = 0; a < 3; a++) {
                    final float[] t = proj(rot(ax[a][0], ax[a][1], ax[a][2], roll, pitch), ccx, ccy, s);
                    p.setColor(COL[a]);
                    c.drawLine(o[0], o[1], t[0], t[1], p);
                    p.setStyle(Paint.Style.FILL);
                    c.drawText(NAME[a], t[0] + 4 * d, t[1] - 4 * d, p);
                    p.setStyle(Paint.Style.STROKE);
                }
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xFF888888);
                p.setTextSize(11 * d);
                c.drawText("Inclinaison seulement (pas de rotation à plat). Unités brutes / 512 = g, non calibré.",
                        8 * d, h - 10 * d, p);
            }
            if (isAttachedToWindow()) postInvalidateDelayed(200);
        }

        private static float[] rot(float x, float y, float z, float roll, float pitch) {
            final float cr = (float) Math.cos(roll), sr = (float) Math.sin(roll);
            final float y1 = y * cr - z * sr;
            final float z1 = y * sr + z * cr;
            final float cp = (float) Math.cos(pitch), sp = (float) Math.sin(pitch);
            final float x2 = x * cp + z1 * sp;
            final float z2 = -x * sp + z1 * cp;
            return new float[]{x2, y1, z2};
        }

        private static float[] proj(float[] v, float cx, float cy, float s) {
            final float f = 6f / (6f + v[2]);
            return new float[]{cx + v[0] * s * f, cy - v[1] * s * f};
        }
    }
}
