// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (c) 2026 smbplayer contributors
package com.smbplayer.tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Paints lyric lines straight onto a canvas instead of virtualising them in a list.
 *
 * <p>Rows are laid out once per size change and every frame draws from {@link #rows}, so a
 * highlight can never end up on a recycled view, and scrolling is a single float offset rather
 * than a stack of smooth-scroll requests. The row that contains the playback position is always
 * the one painted in the accent colour.
 */
final class LyricsPanel extends View {
    interface Listener {
        /** Tap on blank space, or any tap while seeking is disabled (controls hidden). */
        void onTap();
        /** Tap on a lyric line while the controls are visible. */
        void onLineTap(int index);
        /** The user started dragging, so playback should stop following. */
        void onUserScroll();
        /** The drag ended; following may resume after a quiet period. */
        void onScrollIdle();
    }

    private static final int ACTIVE_COLOR = 0xff69e1f3;
    private static final int IDLE_COLOR = 0xffcccccc;

    private final TextPaint idlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint activePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cursorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fadePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF cursorRect = new RectF();
    private Shader fadeShader;
    private final int touchSlop;
    private final float density;
    private final float textSize;
    private final float lineHeight;
    private final float rowGap;

    private List<Lyrics.Line> lines = Collections.emptyList();
    private boolean synced;
    private int activeLine = -1, cursor = -1;

    private boolean following = true;
    private boolean seekEnabled = true;
    private boolean reportedScroll;

    private Row[] rows = new Row[0];
    private float totalHeight, offset, target;
    private boolean animating;

    private float downY, lastY;
    private Listener listener;

    private static final class Row {
        String[] segments;
        float top;
        float height;
    }

    LyricsPanel(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().scaledDensity;
        textSize = 22f * density;
        lineHeight = textSize * 1.34f;
        rowGap = textSize * 0.42f;
        idlePaint.setTextSize(textSize);
        idlePaint.setColor(IDLE_COLOR);
        activePaint.setTextSize(textSize);
        activePaint.setColor(ACTIVE_COLOR);
        activePaint.setTypeface(Typeface.DEFAULT_BOLD);
        cursorPaint.setStyle(Paint.Style.STROKE);
        cursorPaint.setStrokeWidth(2f * context.getResources().getDisplayMetrics().density);
        cursorPaint.setColor(ACTIVE_COLOR);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setFocusable(false);
        setFocusableInTouchMode(false);
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setListener(Listener value) {
        listener = value;
    }

    /** Lines arrive after the metadata load; an empty list clears the panel. */
    void setLines(List<Lyrics.Line> value, boolean timed) {
        lines = value == null ? Collections.emptyList() : value;
        synced = timed;
        activeLine = -1;
        cursor = -1;
        offset = 0f;
        target = 0f;
        animating = false;
        rows = new Row[0];
        totalHeight = 0f;
        layoutRows();
        if (following) followActive();
        invalidate();
    }

    boolean hasLines() {
        return !lines.isEmpty();
    }

    boolean isSynced() {
        return synced && !lines.isEmpty();
    }

    void setSeekEnabled(boolean value) {
        seekEnabled = value;
    }

    void setFollowing(boolean value) {
        following = value;
        animating = false;
        if (value) followActive(); else invalidate();
    }

    boolean isFollowing() {
        return following;
    }

    int activeLine() {
        return activeLine;
    }

    int cursor() {
        return cursor;
    }

    void setCursor(int index) {
        cursor = index;
        if (cursor >= 0 && cursor < rows.length) reveal(cursor);
        invalidate();
    }

    void moveCursor(int delta) {
        if (lines.isEmpty()) return;
        int next = cursor < 0 ? activeLine + delta : cursor + delta;
        setCursor(Math.max(0, Math.min(lines.size() - 1, next)));
    }

    /** Point the highlight at the line that contains {@code millis}; only follow scrolls. */
    void setPlaybackPosition(long millis) {
        if (!synced || lines.isEmpty()) return;
        int index = lineAt(millis);
        if (index < 0) {
            if (activeLine != -1) {
                activeLine = -1;
                invalidate();
            }
            return;
        }
        int previous = activeLine;
        activeLine = index;
        if (following && index != previous) followActive();
        invalidate();
    }

    private int lineAt(long millis) {
        int left = 0, right = lines.size();
        while (left < right) {
            int mid = (left + right) >>> 1;
            if (lines.get(mid).millis <= millis) left = mid + 1; else right = mid;
        }
        return left - 1;
    }

    private float maxOffset() {
        return rows.length == 0 ? 0f : centreOf(rows.length - 1);
    }

    private float minOffset() {
        return rows.length == 0 ? 0f : centreOf(0);
    }

    private float clampOffset(float value) {
        return Math.max(minOffset(), Math.min(maxOffset(), value));
    }

    private float centreOf(int index) {
        Row row = rows[index];
        return row.top + row.height / 2f;
    }

    private void followActive() {
        if (activeLine < 0 || rows.length == 0) {
            offset = target = minOffset();
            animating = false;
            return;
        }
        target = clampOffset(centreOf(activeLine));
        if (!isAttachedToWindow() || Math.abs(target - offset) < 1f) {
            offset = target;
            animating = false;
            return;
        }
        if (!animating) {
            animating = true;
            postOnAnimation(step);
        }
    }

    private final Runnable step = new Runnable() {
        @Override public void run() {
            if (!animating) return;
            float distance = target - offset;
            if (Math.abs(distance) < 1f) {
                offset = target;
                animating = false;
                invalidate();
                return;
            }
            offset += distance * 0.16f;
            invalidate();
            postOnAnimation(this);
        }
    };

    private void reveal(int index) {
        if (index < 0 || index >= rows.length || getHeight() <= 0) return;
        float top = getHeight() / 2f + rows[index].top - offset;
        float bottom = top + rows[index].height;
        float edge = getHeight() * 0.12f;
        if (top >= edge && bottom <= getHeight() - edge) return;
        offset = clampOffset(centreOf(index));
        target = offset;
        animating = false;
        invalidate();
    }

    private void layoutRows() {
        Row[] built = new Row[lines.size()];
        float width = Math.max(1f, getWidth() - getPaddingLeft() - getPaddingRight() - 12f * density);
        float y = 0f;
        for (int i = 0; i < lines.size(); i++) {
            Row row = new Row();
            row.segments = wrap(lines.get(i).text, width);
            row.height = row.segments.length * lineHeight;
            row.top = y;
            built[i] = row;
            y += row.height + rowGap;
        }
        rows = built;
        totalHeight = built.length == 0 ? 0f : y - rowGap;
    }

    /** Greedy wrap that prefers breaking at a space; caps at four rows with an ellipsis. */
    private String[] wrap(String text, float width) {
        ArrayList<String> out = new ArrayList<>();
        if (text.isEmpty()) {
            out.add("");
            return new String[]{""};
        }
        int start = 0;
        while (start < text.length() && out.size() < 4) {
            int count = activePaint.breakText(text, start, text.length(), true, width, null);
            if (count <= 0) count = 1;
            int end = Math.min(text.length(), start + count);
            if (end < text.length()) {
                int space = text.lastIndexOf(' ', end);
                if (space > start) end = space;
            }
            out.add(text.substring(start, end).trim());
            start = end;
            while (start < text.length() && text.charAt(start) == ' ') start++;
        }
        if (start < text.length() && !out.isEmpty()) {
            int last = out.size() - 1;
            out.set(last, TextUtils.ellipsize(out.get(last) + text.substring(start), activePaint, width,
                    TextUtils.TruncateAt.END).toString());
        }
        // Pull a one or two character orphan back onto the previous line; the text is centred,
        // so a few percent of overflow stays inside the panel instead of leaving a lonely glyph.
        while (out.size() > 1 && out.get(out.size() - 1).length() <= 2
                && activePaint.measureText(out.get(out.size() - 2) + " " + out.get(out.size() - 1)) <= width * 1.08f) {
            int tail = out.size() - 1;
            out.set(tail - 1, out.get(tail - 1) + (out.get(tail).charAt(0) < 0x2e80 ? " " : "") + out.get(tail));
            out.remove(tail);
        }
        return out.toArray(new String[0]);
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        // Rows that scroll past the edges fade out instead of being cut in half by the clip.
        fadeShader = new LinearGradient(0f, 0f, 0f, Math.max(1f, height),
                new int[]{0x00000000, 0xff000000, 0xff000000, 0x00000000},
                new float[]{0f, 0.10f, 0.90f, 1f}, Shader.TileMode.CLAMP);
        fadePaint.setShader(fadeShader);
        fadePaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        layoutRows();
        if (following) followActive();
        else offset = clampOffset(offset);
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (rows.length == 0 || getHeight() <= 0) return;
        int layer = canvas.saveLayer(0f, 0f, getWidth(), getHeight(), null);
        float height = getHeight();
        float middle = height / 2f;
        float half = height / 2f;
        for (int i = 0; i < rows.length; i++) {
            Row row = rows[i];
            float top = middle + row.top - offset;
            if (top > height || top + row.height < 0) continue;
            float rowCentre = top + row.height / 2f;
            float distance = half <= 0 ? 0f : Math.min(1f, Math.abs(rowCentre - middle) / half);
            int alpha = Math.max(96, (int) (255f * (1f - 0.45f * distance * distance)));
            boolean highlight = synced && i == activeLine;
            TextPaint paint = highlight ? activePaint : idlePaint;
            paint.setAlpha(alpha);
            for (int s = 0; s < row.segments.length; s++) {
                String segment = row.segments[s];
                float segmentWidth = paint.measureText(segment);
                float x = getPaddingLeft() + (getWidth() - getPaddingLeft() - getPaddingRight() - segmentWidth) / 2f;
                float baseline = top + s * lineHeight + (lineHeight - (paint.descent() + paint.ascent())) / 2f;
                canvas.drawText(segment, x, baseline, paint);
            }
            if (i == cursor) {
                cursorRect.set(getPaddingLeft() + 6f, top + 2f,
                        getWidth() - getPaddingRight() - 6f, top + row.height - 2f);
                canvas.drawRoundRect(cursorRect, 8f, 8f, cursorPaint);
            }
        }
        idlePaint.setAlpha(255);
        activePaint.setAlpha(255);
        if (fadeShader != null) canvas.drawRect(0f, 0f, getWidth(), getHeight(), fadePaint);
        canvas.restoreToCount(layer);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                reportedScroll = false;
                downY = lastY = event.getY();
                animating = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float y = event.getY();
                if (!reportedScroll && Math.abs(y - downY) > touchSlop) {
                    reportedScroll = true;
                    if (seekEnabled && listener != null) listener.onUserScroll();
                }
                if (reportedScroll && seekEnabled) {
                    offset = clampOffset(offset - (y - lastY));
                    target = offset;
                    invalidate();
                }
                lastY = y;
                return true;
            }
            case MotionEvent.ACTION_UP: {
                boolean moved = Math.abs(event.getY() - downY) > touchSlop;
                if (moved) {
                    if (seekEnabled && listener != null) listener.onScrollIdle();
                } else if (!seekEnabled) {
                    if (listener != null) listener.onTap();
                } else {
                    int index = indexAt(event.getY());
                    if (listener != null) {
                        if (index >= 0) listener.onLineTap(index); else listener.onTap();
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                if (reportedScroll && seekEnabled && listener != null) listener.onScrollIdle();
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    private int indexAt(float y) {
        if (rows.length == 0 || getHeight() <= 0) return -1;
        float content = y - getHeight() / 2f + offset;
        int left = 0, right = rows.length - 1, found = -1;
        while (left <= right) {
            int mid = (left + right) >>> 1;
            Row row = rows[mid];
            if (content < row.top) right = mid - 1;
            else if (content > row.top + row.height) left = mid + 1;
            else {
                found = mid;
                break;
            }
        }
        return found;
    }
}
