package org.ry007.agent.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.view.MotionEvent;
import android.view.View;

import org.ry007.agent.core.PuzzleLayout;

import java.util.ArrayList;
import java.util.List;

/**
 * Пазл для окна цели (ADR-019): значок приложения, которое подросток открывает, крупно на фоне, разрезанный на части с выступами и
 * впадинами. Части разбросаны под доской; часть перетаскивается пальцем и прилипает к своему месту ближе порога. Раскладка, формы краёв
 * и проверка «собрано» — чистая логика {@link PuzzleLayout} (JVM-тесты), здесь только рисование и касания.
 */
final class PuzzleView extends View {
    interface Listener {
        void onSolved();
    }

    private final Bitmap icon;
    private final int rows, cols;
    private final long seed;
    private final Listener listener;
    private PuzzleLayout layout;
    private Bitmap board;
    private Path[] paths;
    private final List<Integer> order = new ArrayList<>();   // порядок рисования: последняя — сверху
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint ghostPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint frame = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int dragging = -1;
    private float dragDx, dragDy;
    private boolean solvedReported;

    PuzzleView(Context c, Bitmap icon, int rows, int cols, long seed, Listener listener) {
        super(c);
        this.icon = icon;
        this.rows = rows;
        this.cols = cols;
        this.seed = seed;
        this.listener = listener;
        ghostPaint.setAlpha(60);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(UiKit.dp(c, 1) * 1.5f);
        stroke.setColor(Color.argb(170, 30, 30, 30));
        frame.setStyle(Paint.Style.STROKE);
        frame.setStrokeWidth(UiKit.dp(c, 2));
        frame.setColor(Color.argb(120, 90, 90, 90));
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        setMeasuredDimension(w, Math.round(w * 1.5f));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) return;
        float margin = w * 0.06f;
        int bs = Math.round(w * 0.64f);
        float bx = (w - bs) / 2f, by = margin;
        float cw = (float) bs / cols, ch = (float) bs / rows;
        float areaY = by + bs + margin * 0.5f;
        layout = new PuzzleLayout(seed, rows, cols, cw, ch, bx, by, 0f, areaY, w, h - areaY);
        board = composeBoard(bs);
        paths = new Path[layout.count];
        order.clear();
        for (int i = 0; i < layout.count; i++) {
            paths[i] = piecePath(i, cw, ch);
            order.add(i);
        }
        // перемешанный порядок «по высоте», чтобы сверху не оказывались части по порядку
        java.util.Collections.shuffle(order, new java.util.Random(seed ^ 0x5DEECE66DL));
    }

    /** Картинка пазла: мягкий фон и значок приложения крупно по центру. */
    private Bitmap composeBoard(int bs) {
        Bitmap b = Bitmap.createBitmap(bs, bs, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(b);
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setShader(new LinearGradient(0, 0, bs, bs, Color.rgb(120, 170, 235), Color.rgb(250, 200, 140), Shader.TileMode.CLAMP));
        cv.drawRect(0, 0, bs, bs, bg);
        int side = Math.round(bs * 0.74f);
        float left = (bs - side) / 2f;
        cv.drawBitmap(icon, null, new android.graphics.RectF(left, left, left + side, left + side), bitmapPaint);
        return b;
    }

    /** Контур части в её координатах (левый верхний угол клетки в 0,0): края по часовой стрелке, выступы и впадины кубическими кривыми. */
    private Path piecePath(int i, float cw, float ch) {
        Path p = new Path();
        p.moveTo(0, 0);
        addEdge(p, 0, 0, cw, 0, layout.edge(i, PuzzleLayout.TOP));
        addEdge(p, cw, 0, cw, ch, layout.edge(i, PuzzleLayout.RIGHT));
        addEdge(p, cw, ch, 0, ch, layout.edge(i, PuzzleLayout.BOTTOM));
        addEdge(p, 0, ch, 0, 0, layout.edge(i, PuzzleLayout.LEFT));
        p.close();
        return p;
    }

    /** Один край от A к B. Наружу (при обходе по часовой, y вниз) смотрит нормаль (ey, -ex); tab — туда, blank — в обратную сторону. */
    private static void addEdge(Path p, float ax, float ay, float bx, float by, int type) {
        if (type == PuzzleLayout.FLAT) {
            p.lineTo(bx, by);
            return;
        }
        float ex = bx - ax, ey = by - ay;
        float len = (float) Math.hypot(ex, ey);
        float nx = ey / len, ny = -ex / len;
        float k = len * 0.8f * type;   // высота выступа не больше ~0,24 длины края
        p.lineTo(ax + ex * 0.36f, ay + ey * 0.36f);
        p.cubicTo(pt(ax, ex, nx, k, 0.40f, 0.10f), pt(ay, ey, ny, k, 0.40f, 0.10f),
                pt(ax, ex, nx, k, 0.28f, 0.14f), pt(ay, ey, ny, k, 0.28f, 0.14f),
                pt(ax, ex, nx, k, 0.30f, 0.22f), pt(ay, ey, ny, k, 0.30f, 0.22f));
        p.cubicTo(pt(ax, ex, nx, k, 0.32f, 0.32f), pt(ay, ey, ny, k, 0.32f, 0.32f),
                pt(ax, ex, nx, k, 0.68f, 0.32f), pt(ay, ey, ny, k, 0.68f, 0.32f),
                pt(ax, ex, nx, k, 0.70f, 0.22f), pt(ay, ey, ny, k, 0.70f, 0.22f));
        p.cubicTo(pt(ax, ex, nx, k, 0.72f, 0.14f), pt(ay, ey, ny, k, 0.72f, 0.14f),
                pt(ax, ex, nx, k, 0.60f, 0.10f), pt(ay, ey, ny, k, 0.60f, 0.10f),
                ax + ex * 0.64f, ay + ey * 0.64f);
        p.lineTo(bx, by);
    }

    /** Координата точки: вдоль края u (доля длины) и наружу v (доля k). Вызывается отдельно для x и для y. */
    private static float pt(float a, float e, float n, float k, float u, float v) {
        return a + e * u + n * k * v;
    }

    @Override
    protected void onDraw(Canvas c) {
        if (layout == null) return;
        float bs = cols * layout.cellW;
        c.drawBitmap(board, layout.boardX, layout.boardY, ghostPaint);   // подсказка: бледная картинка на доске
        c.drawRect(layout.boardX, layout.boardY, layout.boardX + bs, layout.boardY + rows * layout.cellH, frame);
        for (int i = 0; i < layout.count; i++) if (layout.placed(i)) drawPiece(c, i);
        for (int idx : order) if (!layout.placed(idx)) drawPiece(c, idx);
    }

    private void drawPiece(Canvas c, int i) {
        int r = i / cols, col = i % cols;
        c.save();
        c.translate(layout.x(i), layout.y(i));
        c.clipPath(paths[i]);
        c.drawBitmap(board, -col * layout.cellW, -r * layout.cellH, bitmapPaint);
        c.restore();
        c.save();
        c.translate(layout.x(i), layout.y(i));
        c.drawPath(paths[i], stroke);
        c.restore();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (layout == null) return false;
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                for (int k = order.size() - 1; k >= 0; k--) {
                    int i = order.get(k);
                    if (layout.placed(i)) continue;
                    float m = Math.min(layout.cellW, layout.cellH) * 0.15f;
                    if (x >= layout.x(i) - m && x <= layout.x(i) + layout.cellW + m && y >= layout.y(i) - m && y <= layout.y(i) + layout.cellH + m) {
                        dragging = i;
                        dragDx = x - layout.x(i);
                        dragDy = y - layout.y(i);
                        order.remove(k);
                        order.add(i);   // наверх
                        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);   // не прокручивать окно, пока тащим часть
                        invalidate();
                        return true;
                    }
                }
                return false;
            }
            case MotionEvent.ACTION_MOVE:
                if (dragging >= 0) {
                    float nx = Math.max(0, Math.min(getWidth() - layout.cellW, x - dragDx));
                    float ny = Math.max(0, Math.min(getHeight() - layout.cellH, y - dragDy));
                    layout.moveTo(dragging, nx, ny);
                    invalidate();
                    return true;
                }
                return false;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragging >= 0) {
                    layout.drop(dragging, layout.x(dragging), layout.y(dragging));
                    dragging = -1;
                    invalidate();
                    if (layout.solved() && !solvedReported) {
                        solvedReported = true;
                        listener.onSolved();
                    }
                    return true;
                }
                return false;
            default:
                return false;
        }
    }
}
