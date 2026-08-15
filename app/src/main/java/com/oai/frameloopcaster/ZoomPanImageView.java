package com.oai.frameloopcaster;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

public final class ZoomPanImageView extends View {
    public interface Listener {
        void onFramingChanged(float zoom, float centerX, float centerY);
    }

    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint backgroundPaint = new Paint();
    private Bitmap bitmap;
    private float outputAspect = 16f / 9f;
    private boolean dualView;
    private float zoom = 1f;
    private float centerX = 0f;
    private float centerY = 0f;
    private Listener listener;

    public ZoomPanImageView(Context context) {
        super(context);
        backgroundPaint.setColor(Color.BLACK);
        scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                zoom = clamp(zoom * detector.getScaleFactor(), minimumZoom(), 4f);
                invalidate();
                notifyListener();
                return true;
            }
        });
        gestureDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }

            @Override public boolean onSingleTapUp(MotionEvent e) {
                return performClick();
            }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
                float w = Math.max(1f, getWidth());
                float h = Math.max(1f, getHeight());
                centerX = clamp(centerX + 2f * distanceX / w, -1f, 1f);
                centerY = clamp(centerY + 2f * distanceY / h, -1f, 1f);
                invalidate();
                notifyListener();
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                resetFraming();
                return true;
            }
        });
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void resetFraming() {
        zoom = 1f;
        centerX = 0f;
        centerY = 0f;
        invalidate();
        notifyListener();
    }

    public void setImageBitmap(Bitmap bitmap) {
        this.bitmap = bitmap;
        zoom = Math.max(zoom, minimumZoom());
        invalidate();
    }

    public void setOutputAspect(float outputAspect) {
        if (!Float.isFinite(outputAspect) || outputAspect <= 0f) return;
        this.outputAspect = outputAspect;
        zoom = Math.max(zoom, minimumZoom());
        requestLayout();
        invalidate();
        notifyListener();
    }

    public void setDualView(boolean dualView) {
        this.dualView = dualView;
        zoom = Math.max(zoom, minimumZoom());
        invalidate();
        notifyListener();
    }

    public boolean isDualView() { return dualView; }

    public float getZoomFactor() { return zoom; }
    public float getCenterXNormalized() { return centerX; }
    public float getCenterYNormalized() { return centerY; }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        boolean a = scaleDetector.onTouchEvent(event);
        boolean b = gestureDetector.onTouchEvent(event);
        return a || b || super.onTouchEvent(event);
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int desiredHeight = Math.max(1, Math.round(width / outputAspect));
        int heightMode = MeasureSpec.getMode(heightMeasureSpec);
        int heightSize = MeasureSpec.getSize(heightMeasureSpec);
        int height = heightMode == MeasureSpec.EXACTLY
                ? heightSize
                : (heightMode == MeasureSpec.AT_MOST ? Math.min(desiredHeight, heightSize) : desiredHeight);
        setMeasuredDimension(width, Math.max(1, height));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawRect(0, 0, getWidth(), getHeight(), backgroundPaint);
        if (bitmap == null || bitmap.isRecycled()) return;

        RectF frame = outputFrame();
        canvas.save();
        canvas.clipRect(frame);
        if (dualView) drawDual(canvas, frame);
        else drawFramedCopy(canvas, frame, zoom, centerX, centerY);
        canvas.restore();
    }

    private void drawDual(Canvas canvas, RectF frame) {
        float sourceAspect = (float) bitmap.getWidth() / Math.max(1, bitmap.getHeight());
        float leftWidth = Math.min(frame.width(), frame.height() * sourceAspect);
        RectF left = new RectF(frame.left, frame.top, frame.left + leftWidth, frame.bottom);
        canvas.drawBitmap(bitmap, null, left, bitmapPaint);

        RectF right = new RectF(left.right, frame.top, frame.right, frame.bottom);
        if (right.width() > 1f) {
            canvas.save();
            canvas.clipRect(right);
            drawFramedCopy(canvas, right, Math.max(1f, zoom), centerX, centerY);
            canvas.restore();
        }
    }

    private void drawFramedCopy(Canvas canvas, RectF target, float zoomFactor,
                                float normalizedX, float normalizedY) {
        float sourceWidth = Math.max(1, bitmap.getWidth());
        float sourceHeight = Math.max(1, bitmap.getHeight());
        float base = Math.max(target.width() / sourceWidth, target.height() / sourceHeight);
        float scale = base * zoomFactor;
        float scaledWidth = sourceWidth * scale;
        float scaledHeight = sourceHeight * scale;
        float availableX = Math.max(0f, (scaledWidth - target.width()) / 2f);
        float availableY = Math.max(0f, (scaledHeight - target.height()) / 2f);
        float left = target.centerX() - scaledWidth / 2f - normalizedX * availableX;
        float top = target.centerY() - scaledHeight / 2f - normalizedY * availableY;
        canvas.drawBitmap(bitmap, null,
                new RectF(left, top, left + scaledWidth, top + scaledHeight), bitmapPaint);
    }

    private RectF outputFrame() {
        float width = getWidth();
        float height = width / outputAspect;
        if (height > getHeight()) {
            height = getHeight();
            width = height * outputAspect;
        }
        float left = (getWidth() - width) / 2f;
        float top = (getHeight() - height) / 2f;
        return new RectF(left, top, left + width, top + height);
    }

    private float minimumZoom() {
        if (dualView || bitmap == null || bitmap.getWidth() <= 0 || bitmap.getHeight() <= 0) return 1f;
        float sourceAspect = (float) bitmap.getWidth() / bitmap.getHeight();
        float fitOverCover = sourceAspect > outputAspect
                ? outputAspect / sourceAspect
                : sourceAspect / outputAspect;
        return clamp(fitOverCover, 0.05f, 1f);
    }

    private void notifyListener() {
        if (listener != null) listener.onFramingChanged(zoom, centerX, centerY);
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }
}
