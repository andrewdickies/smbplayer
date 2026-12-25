// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (c) 2026 smbplayer contributors
package com.smbplayer.tv;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

import jcifs.CIFSContext;

/**
 * Full-screen lyric editor laid over the music player. Wide windows (width > height) show the
 * lyric list beside the action buttons; tall windows stack them in a single column. Every edit
 * stays in memory until Save, which writes the .lrc file and the audio tag together.
 */
final class LyricsManagerView extends FrameLayout {
    private static final long STEP = 500L;

    private static final class EditLine {
        long millis;
        String text;
        EditLine(long millis, String text) { this.millis = millis; this.text = text; }
    }

    private final MusicViewer viewer;
    private final MainActivity host;
    private final List<EditLine> lines = new ArrayList<>();
    private final List<List<Button>> rows = new ArrayList<>();
    private final Deque<String> undo = new ArrayDeque<>();
    private final Deque<Integer> undoSelection = new ArrayDeque<>();

    private boolean wide, dirty, saving, saveThenClose;
    private int selected = -1;
    private MainActivity.Entry existingLrc;
    private boolean embeddedPresent;

    private ListView listView;
    private BaseAdapter adapter;
    private TextView sourceView, statusView, emptyView;
    private Button backButton, saveButton, editButton, insertButton, deleteButton,
            minusButton, plusButton, setNowButton, shiftMinusButton, shiftPlusButton,
            undoButton, deleteAllButton;

    LyricsManagerView(MusicViewer viewer) {
        super(viewer.activity());
        this.viewer = viewer;
        this.host = viewer.activity();
        setBackgroundColor(0xff121212);
        setClickable(true);
        setFocusable(false);
        setPadding(host.dp(16), host.dp(8), host.dp(16), host.dp(8));
        setVisibility(GONE);
    }

    // ------------------------------------------------------------------ lifecycle

    void open() {
        lines.clear();
        undo.clear();
        undoSelection.clear();
        dirty = false;
        saving = false;
        saveThenClose = false;
        existingLrc = viewer.lyricsFile();
        embeddedPresent = viewer.hasEmbeddedLyrics();
        List<Lyrics.Line> source = viewer.displayedLyrics();
        boolean synced = viewer.displayedSynced();
        boolean generated = false;
        for (Lyrics.Line line : source) {
            if (synced) lines.add(new EditLine(Math.max(0, line.millis / 10 * 10), line.text));
            else {
                lines.add(new EditLine(lines.size() * 3000L, line.text));
                generated = true;
            }
        }
        if (generated) Toast.makeText(host, "原歌词没有时间戳，已按每句 3 秒生成时间轴", Toast.LENGTH_LONG).show();
        long position = viewer.currentPosition();
        selected = -1;
        for (int i = 0; i < lines.size(); i++) if (lines.get(i).millis <= position) selected = i;
        if (selected < 0 && !lines.isEmpty()) selected = 0;
        wide = wideNow();
        build(wide);
        setVisibility(VISIBLE);
        post(this::focusInitial);
    }

    /** First focus inside the editor: the highlighted lyric, or the only useful key when there are no lyrics yet. */
    private void focusInitial() {
        if (getVisibility() != VISIBLE) return;
        if (listView != null && !lines.isEmpty()) {
            listView.requestFocusFromTouch();
            listView.setSelection(Math.max(0, selected - 2));
            return;
        }
        Button first = insertButton != null && insertButton.isEnabled() ? insertButton : firstAction();
        if (first == null) first = saveButton;
        if (first != null && first.isEnabled()) first.requestFocus();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0 || getVisibility() != VISIBLE) return;
        if (getChildCount() > 0 && (w > h) != wide) post(this::refreshLayout);
    }

    /** Called after a rotation or resize: rebuild only when portrait/landscape actually flipped. */
    void refreshLayout() {
        if (getVisibility() != VISIBLE) return;
        boolean next = wideNow();
        if (getChildCount() == 0 || next != wide) {
            wide = next;
            build(wide);
            post(this::focusInitial);
        }
    }

    private boolean wideNow() {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) {
            View decor = host.getWindow().getDecorView();
            w = decor.getWidth(); h = decor.getHeight();
        }
        if (w <= 0 || h <= 0) {
            android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
            w = metrics.widthPixels; h = metrics.heightPixels;
        }
        return w > h;
    }

    // ------------------------------------------------------------------ views

    private void build(boolean wide) {
        this.wide = wide;
        removeAllViews();
        rows.clear();
        LinearLayout column = new LinearLayout(host);
        column.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = new LinearLayout(host);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        backButton = host.iconButton("back", "返回", this::handleBack);
        top.addView(backButton);
        TextView title = label(viewer.currentSongTitle() + " · 歌词管理", wide ? 23 : 20, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleSpace = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        titleSpace.leftMargin = host.dp(10);
        titleSpace.rightMargin = host.dp(8);
        top.addView(title, titleSpace);
        statusView = label("", 18, MainActivity.SECONDARY);
        statusView.setSingleLine(true);
        top.addView(statusView);
        saveButton = action("保存", this::save);
        LinearLayout.LayoutParams saveSpace = new LinearLayout.LayoutParams(host.dp(wide ? 96 : 86), host.dp(44));
        saveSpace.leftMargin = host.dp(8);
        top.addView(saveButton, saveSpace);
        column.addView(top, new LinearLayout.LayoutParams(-1, host.dp(46)));

        sourceView = label("", wide ? 17 : 16, MainActivity.SECONDARY);
        sourceView.setPadding(host.dp(4), host.dp(2), 0, host.dp(6));
        sourceView.setSingleLine(true);
        sourceView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        column.addView(sourceView, new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout listPane = new FrameLayout(host);
        listPane.setPadding(0, 0, host.dp(wide ? 10 : 0), 0);
        listView = new ListView(host);
        listView.setId(View.generateViewId());
        listView.setFocusable(true);
        listView.setFocusableInTouchMode(true);
        listView.setDivider(new ColorDrawable(Color.TRANSPARENT));
        listView.setDividerHeight(host.dp(6));
        listView.setDrawSelectorOnTop(true);
        host.styleListFocus(listView, 0x2268c9dd);
        adapter = new BaseAdapter() {
            @Override public int getCount() { return lines.size(); }
            @Override public Object getItem(int position) { return lines.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View recycled, ViewGroup parent) {
                TextView row = recycled instanceof TextView ? (TextView) recycled : new TextView(host);
                row.setTextSize(wide ? 21 : 20);
                row.setSingleLine(true);
                row.setEllipsize(TextUtils.TruncateAt.END);
                row.setIncludeFontPadding(false);
                row.setPadding(host.dp(12), host.dp(12), host.dp(12), host.dp(12));
                row.setTextColor(Color.WHITE);
                EditLine line = lines.get(position);
                row.setText(timeText(line.millis) + "   " + (line.text == null || line.text.isEmpty() ? "（空）" : line.text));
                row.setBackground(position == selected
                        ? host.buttonBackground(0xff24383e, Color.TRANSPARENT)
                        : new ColorDrawable(Color.TRANSPARENT));
                return row;
            }
        };
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < lines.size()) select(position);
        });
        listView.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < lines.size()) { select(position); showLineMenu(); }
            return true;
        });
        listView.setOnKeyListener((v, keyCode, event) -> listKey(keyCode, event));
        listPane.addView(listView, new FrameLayout.LayoutParams(-1, -1));
        emptyView = label("暂无歌词，按「新增一句」开始新建", wide ? 20 : 19, MainActivity.SECONDARY);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setVisibility(lines.isEmpty() ? View.VISIBLE : View.GONE);
        listPane.addView(emptyView, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        minusButton = action("−0.5s", () -> shiftSelected(-STEP));
        setNowButton = action("当前时间", this::setSelectedToNow);
        plusButton = action("+0.5s", () -> shiftSelected(STEP));
        editButton = action("编辑文本", this::editSelectedText);
        insertButton = action("插入下一句", this::insertNext);
        deleteButton = action("删除此句", this::deleteSelected);
        shiftMinusButton = action("整体 −0.5s", () -> shiftAll(-STEP));
        shiftPlusButton = action("整体 +0.5s", () -> shiftAll(STEP));
        undoButton = action("撤销", this::undo);
        deleteAllButton = action("删除整份歌词", this::confirmDeleteAll);

        LinearLayout pane = new LinearLayout(host);
        pane.setOrientation(LinearLayout.VERTICAL);
        addRow(pane, new Button[] {minusButton, setNowButton, plusButton}, 0);
        addRow(pane, new Button[] {editButton, insertButton, deleteButton}, host.dp(8));
        addRow(pane, new Button[] {shiftMinusButton, shiftPlusButton, undoButton}, host.dp(14));
        addRow(pane, new Button[] {deleteAllButton}, host.dp(8));
        ScrollView scroll = new ScrollView(host);
        scroll.setFocusable(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(pane, new ScrollView.LayoutParams(-1, -2));

        LinearLayout content = new LinearLayout(host);
        if (wide) {
            content.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, -1, 1.15f);
            content.addView(listPane, left);
            LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, -1, 1f);
            content.addView(scroll, right);
        } else {
            content.setOrientation(LinearLayout.VERTICAL);
            content.addView(listPane, new LinearLayout.LayoutParams(-1, 0, 1));
            scroll.setPadding(0, host.dp(10), 0, host.dp(4));
            content.addView(scroll, new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        column.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        addView(column, new LayoutParams(-1, -1));

        updateSource();
        refreshAfterEdit();
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(host);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private Button action(String text, Runnable run) {
        Button button = host.button(text, run);
        button.setTextSize(wide ? 18 : 19);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(host.dp(4), 0, host.dp(4), 0);
        return button;
    }

    private void addRow(LinearLayout pane, Button[] buttons, int topMargin) {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowSpace = new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowSpace.topMargin = topMargin;
        List<Button> captured = new ArrayList<>();
        for (Button button : buttons) {
            LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(0, host.dp(wide ? 42 : 46), 1);
            space.setMargins(host.dp(3), 0, host.dp(3), 0);
            row.addView(button, space);
            captured.add(button);
        }
        pane.addView(row, rowSpace);
        rows.add(captured);
    }

    static String timeText(long millis) {
        long ms = Math.max(0, millis);
        return String.format(Locale.ROOT, "%02d:%02d.%02d", ms / 60000, (ms / 1000) % 60, (ms % 1000) / 10);
    }

    // ------------------------------------------------------------------ list + focus

    private boolean listKey(int keyCode, KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            boolean up = keyCode == KeyEvent.KEYCODE_DPAD_UP;
            if (lines.isEmpty()) {
                if (up) { saveButton.requestFocus(); return true; }
                Button first = firstAction();
                if (first != null) first.requestFocus(); else saveButton.requestFocus();
                return true;
            }
            int next = selected + (up ? -1 : 1);
            if (next < 0) { saveButton.requestFocus(); return true; }
            if (next >= lines.size()) {
                Button first = firstAction();
                if (first != null) first.requestFocus(); else saveButton.requestFocus();
                return true;
            }
            select(next);
            return true;
        }
        boolean confirm = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_BUTTON_A;
        if (confirm) {
            if (event.getRepeatCount() == 0) {
                if (selected >= 0 && selected < lines.size()) editSelectedText(); else insertNext();
            } else if (event.getRepeatCount() == 1 && selected >= 0 && selected < lines.size()) {
                showLineMenu();
            }
            return true;
        }
        return false;
    }

    private void select(int index) {
        if (index < 0 || index >= lines.size()) return;
        selected = index;
        if (adapter != null) adapter.notifyDataSetChanged();
        ensureVisible(selected);
        updateSelectionState();
    }

    /** Scrolls only when the row is outside the viewport, so the highlight never jumps to the top edge. */
    private void ensureVisible(int position) {
        if (listView == null || position < 0) return;
        int first = listView.getFirstVisiblePosition();
        int last = listView.getLastVisiblePosition();
        if (position < first || position > last) listView.smoothScrollToPosition(position);
    }

    private Button firstAction() {
        for (List<Button> row : rows) for (Button button : row) if (button.isEnabled()) return button;
        return null;
    }

    private void updateSelectionState() {
        View focused = host.getCurrentFocus();
        boolean has = selected >= 0 && selected < lines.size();
        boolean busy = saving;
        boolean empty = lines.isEmpty();
        if (insertButton != null) {
            insertButton.setText(empty ? "新增一句" : (has ? "插入下一句" : "添加到末尾"));
            setEnabled(insertButton, !busy);
            setEnabled(editButton, !busy && has);
            setEnabled(deleteButton, !busy && has);
            setEnabled(minusButton, !busy && has);
            setEnabled(plusButton, !busy && has);
            setEnabled(setNowButton, !busy && has);
            setEnabled(shiftMinusButton, !busy && !empty);
            setEnabled(shiftPlusButton, !busy && !empty);
            setEnabled(undoButton, !busy && !undo.isEmpty());
            setEnabled(deleteAllButton, !busy && (!empty || existingLrc != null));
            setEnabled(saveButton, !busy);
            setEnabled(backButton, !busy);
        }
        if (statusView != null) statusView.setText(busy ? "正在保存…" : dirty ? "未保存" : (empty && existingLrc == null ? "暂无歌词" : "已同步"));
        if (emptyView != null) emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
        rewireFocus();
        // A key that just switched itself off (Undo, a per-line key after the list emptied) must hand focus on instead of leaving none.
        if (focused != null && focused != listView && (!focused.isEnabled() || !focused.isFocusable())) {
            View target = listView != null && !lines.isEmpty() ? listView : firstAction();
            if (target == null || !target.isEnabled()) target = saveButton;
            if (target != null && target.isEnabled()) target.requestFocus();
        }
    }

    private static void setEnabled(Button button, boolean enabled) {
        if (button != null && button.isEnabled() != enabled) button.setEnabled(enabled);
    }

    /** Relinks the D-pad across whatever buttons are currently enabled, so focus never lands on a disabled key. */
    private void rewireFocus() {
        List<List<Button>> active = new ArrayList<>();
        for (List<Button> row : rows) {
            List<Button> kept = new ArrayList<>();
            for (Button button : row) if (button.isEnabled()) kept.add(button);
            if (!kept.isEmpty()) active.add(kept);
        }
        for (int r = 0; r < active.size(); r++) {
            List<Button> row = active.get(r);
            for (int c = 0; c < row.size(); c++) {
                Button button = row.get(c);
                button.setNextFocusLeftId(c > 0 ? row.get(c - 1).getId() : (wide && listView != null ? listView.getId() : button.getId()));
                button.setNextFocusRightId(c + 1 < row.size() ? row.get(c + 1).getId() : button.getId());
                if (r == 0) button.setNextFocusUpId(listView != null ? listView.getId() : button.getId());
                else {
                    List<Button> above = active.get(r - 1);
                    button.setNextFocusUpId(above.get(Math.min(c, above.size() - 1)).getId());
                }
                if (r == active.size() - 1) button.setNextFocusDownId(listView != null ? listView.getId() : button.getId());
                else {
                    List<Button> below = active.get(r + 1);
                    button.setNextFocusDownId(below.get(Math.min(c, below.size() - 1)).getId());
                }
            }
        }
        Button first = active.isEmpty() ? null : active.get(0).get(0);
        if (listView != null) {
            listView.setNextFocusUpId(saveButton != null ? saveButton.getId() : listView.getId());
            listView.setNextFocusDownId(first != null ? first.getId() : (saveButton != null ? saveButton.getId() : listView.getId()));
            if (wide) {
                Button right = editButton != null && editButton.isEnabled() ? editButton : first;
                listView.setNextFocusRightId(right != null ? right.getId() : listView.getId());
            }
        }
        if (saveButton != null) {
            saveButton.setNextFocusLeftId(backButton != null ? backButton.getId() : saveButton.getId());
            saveButton.setNextFocusRightId(saveButton.getId());
            saveButton.setNextFocusUpId(saveButton.getId());
            saveButton.setNextFocusDownId(first != null ? first.getId() : (listView != null ? listView.getId() : saveButton.getId()));
        }
        if (backButton != null) {
            backButton.setNextFocusLeftId(backButton.getId());
            backButton.setNextFocusRightId(saveButton != null ? saveButton.getId() : backButton.getId());
            backButton.setNextFocusUpId(backButton.getId());
            backButton.setNextFocusDownId(listView != null ? listView.getId() : backButton.getId());
        }
    }

    // ------------------------------------------------------------------ edits

    private void pushUndo() {
        undo.push(encode());
        undoSelection.push(selected);
        if (undo.size() > 40) undo.removeLast();
        if (undoSelection.size() > 40) undoSelection.removeLast();
        dirty = true;
    }

    private String encode() {
        StringBuilder out = new StringBuilder();
        for (EditLine line : lines) out.append(line.millis).append('\t').append(line.text).append('\n');
        return out.toString();
    }

    private void restore(String snapshot) {
        lines.clear();
        for (String row : snapshot.split("\n")) {
            if (row.isEmpty()) continue;
            int tab = row.indexOf('\t');
            if (tab <= 0) continue;
            try {
                lines.add(new EditLine(Long.parseLong(row.substring(0, tab)), row.substring(tab + 1)));
            } catch (NumberFormatException ignored) {}
        }
        if (selected >= lines.size()) selected = lines.size() - 1;
        if (selected < 0 && !lines.isEmpty()) selected = 0;
    }

    private void refreshAfterEdit() {
        if (adapter != null) adapter.notifyDataSetChanged();
        ensureVisible(selected);
        updateSelectionState();
    }

    private void resortAndSelect(EditLine target) {
        Collections.sort(lines, (a, b) -> Long.compare(a.millis, b.millis));
        selected = lines.indexOf(target);
        refreshAfterEdit();
    }

    private void shiftAll(long delta) {
        if (lines.isEmpty() || saving) return;
        pushUndo();
        for (EditLine line : lines) line.millis = Math.max(0, line.millis + delta);
        refreshAfterEdit();
    }

    private void shiftSelected(long delta) {
        if (selected < 0 || selected >= lines.size() || saving) return;
        pushUndo();
        EditLine target = lines.get(selected);
        target.millis = Math.max(0, target.millis + delta);
        resortAndSelect(target);
    }

    private void setSelectedToNow() {
        if (selected < 0 || selected >= lines.size() || saving) return;
        pushUndo();
        EditLine target = lines.get(selected);
        target.millis = Math.max(0, viewer.currentPosition() / 10 * 10);
        resortAndSelect(target);
        Toast.makeText(host, "已设为 " + timeText(target.millis), Toast.LENGTH_SHORT).show();
    }

    private interface TextHandler { void onText(String value); }

    /**
     * Asks for one line of lyric text. Tall windows use a regular dialog; wide windows cannot fit
     * that layout above the keyboard (the soft keyboard covers most of a landscape phone), so the
     * field, its label and both keys share one compact row that stays visible while typing.
     */
    private void showTextPrompt(String title, String shortTitle, String initial, TextHandler handler) {
        final EditText input = inputField(initial);
        if (wideNow()) {
            LinearLayout row = new LinearLayout(host);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(host.dp(14), host.dp(10), host.dp(14), host.dp(10));
            TextView tag = label(shortTitle, 16, MainActivity.SECONDARY);
            tag.setSingleLine(true);
            LinearLayout.LayoutParams tagSpace = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tagSpace.rightMargin = host.dp(10);
            row.addView(tag, tagSpace);
            row.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            final AlertDialog compact = new AlertDialog.Builder(host).setView(row).create();
            Button cancel = host.button("取消", () -> {});
            Button confirm = host.button("确定", () -> {});
            for (Button button : new Button[] {cancel, confirm}) {
                button.setTextSize(19);
                button.setMinHeight(0); button.setMinimumHeight(0);
                button.setPadding(host.dp(4), 0, host.dp(4), 0);
                LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(host.dp(74), host.dp(46));
                space.leftMargin = host.dp(8);
                row.addView(button, space);
            }
            cancel.setOnClickListener(v -> compact.dismiss());
            confirm.setOnClickListener(v -> {
                String value = input.getText().toString().trim();
                if (value.isEmpty()) { Toast.makeText(host, "歌词内容不能为空", Toast.LENGTH_SHORT).show(); return; }
                compact.dismiss();
                handler.onText(value);
            });
            host.showPlaybackDialog(compact);
            focusInput(compact, input);
            return;
        }
        final AlertDialog dialog = new AlertDialog.Builder(host)
                .setTitle(title)
                .setView(wrapInput(input))
                .setNegativeButton("取消", null).setPositiveButton("确定", null).create();
        host.showPlaybackDialog(dialog);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String value = input.getText().toString().trim();
            if (value.isEmpty()) { input.setError("歌词内容不能为空"); return; }
            dialog.dismiss();
            handler.onText(value);
        });
        focusInput(dialog, input);
    }

    private void editSelectedText() {
        if (selected < 0 || selected >= lines.size() || saving) return;
        final EditLine target = lines.get(selected);
        String time = timeText(target.millis);
        showTextPrompt("编辑歌词文本 · " + time, "编辑 " + time, target.text, value -> {
            pushUndo();
            target.text = value;
            refreshAfterEdit();
        });
    }

    private void insertNext() {
        if (saving) return;
        final boolean hasSelection = selected >= 0 && selected < lines.size();
        long time = viewer.currentPosition();
        if (time <= 0) {
            if (hasSelection) time = lines.get(selected).millis + 3000;
            else if (!lines.isEmpty()) time = lines.get(lines.size() - 1).millis + 3000;
        }
        final long stamp = Math.max(0, time / 10 * 10);
        String stampText = timeText(stamp);
        boolean fresh = lines.isEmpty();
        showTextPrompt((fresh ? "新增歌词" : "插入下一句") + " · " + stampText, (fresh ? "新增 " : "插入 ") + stampText, "", value -> {
            pushUndo();
            EditLine created = new EditLine(stamp, value);
            if (hasSelection) lines.add(selected + 1, created); else lines.add(created);
            resortAndSelect(created);
        });
    }

    private void deleteSelected() {
        if (selected < 0 || selected >= lines.size() || saving) return;
        pushUndo();
        lines.remove(selected);
        if (selected >= lines.size()) selected = lines.size() - 1;
        refreshAfterEdit();
    }

    private void confirmDeleteAll() {
        if (saving) return;
        AlertDialog dialog = new AlertDialog.Builder(host).setTitle("删除整份歌词？")
                .setMessage("清空当前全部歌词（可撤销）；保存后才会删除 .lrc 文件并清空音频标签里的歌词。")
                .setNegativeButton("取消", null).setPositiveButton("清空", (d, w) -> {
                    pushUndo();
                    lines.clear();
                    selected = -1;
                    refreshAfterEdit();
                }).create();
        host.showPlaybackDialog(dialog);
    }

    private void undo() {
        if (undo.isEmpty() || saving) return;
        String previous = undo.pop();
        Integer selection = undoSelection.poll();
        restore(previous);
        if (selection != null) selected = Math.max(0, Math.min(selection, lines.size() - 1));
        if (lines.isEmpty()) selected = -1;
        dirty = true;
        refreshAfterEdit();
        Toast.makeText(host, "已撤销", Toast.LENGTH_SHORT).show();
    }

    private void showLineMenu() {
        if (selected < 0 || selected >= lines.size() || saving) return;
        EditLine line = lines.get(selected);
        String[] items = {"编辑文本", "时间 −0.5s", "设为当前播放时间", "时间 +0.5s", "插入下一句", "删除此句"};
        AlertDialog dialog = new AlertDialog.Builder(host)
                .setTitle("第 " + (selected + 1) + " 句 · " + timeText(line.millis))
                .setItems(items, (d, which) -> {
                    if (which == 0) editSelectedText();
                    else if (which == 1) shiftSelected(-STEP);
                    else if (which == 2) setSelectedToNow();
                    else if (which == 3) shiftSelected(STEP);
                    else if (which == 4) insertNext();
                    else if (which == 5) deleteSelected();
                }).create();
        host.showPlaybackDialog(dialog);
    }

    // ------------------------------------------------------------------ save / back

    void handleBack() {
        if (saving) return;
        if (!dirty) { viewer.closeLyricsManager(); return; }
        AlertDialog dialog = new AlertDialog.Builder(host).setTitle("有未保存的修改")
                .setMessage("保存后才会写入 .lrc 文件和音频标签。")
                .setPositiveButton("保存", (d, w) -> { saveThenClose = true; doSave(); })
                .setNegativeButton("放弃", (d, w) -> { dirty = false; viewer.closeLyricsManager(); })
                .setNeutralButton("取消", null).create();
        host.showPlaybackDialog(dialog);
    }

    private void save() {
        if (saving) return;
        if (lines.isEmpty() && (existingLrc != null || embeddedPresent)) {
            AlertDialog confirm = new AlertDialog.Builder(host).setTitle("保存空歌词？")
                    .setMessage("当前没有歌词。保存后将删除 .lrc 文件并清空音频标签里的歌词。")
                    .setNegativeButton("取消", null).setPositiveButton("仍要保存", (d, w) -> doSave()).create();
            host.showPlaybackDialog(confirm);
            return;
        }
        doSave();
    }

    private void doSave() {
        if (saving) return;
        saving = true;
        updateSelectionState();
        Collections.sort(lines, (a, b) -> Long.compare(a.millis, b.millis));
        final List<Lyrics.Line> payload = new ArrayList<>();
        for (EditLine line : lines) payload.add(new Lyrics.Line(Math.max(0, line.millis), line.text));
        final MainActivity.Entry song = viewer.currentSong();
        final MainActivity.Entry existing = existingLrc;
        final CIFSContext smb = viewer.smbContext();
        viewer.runStoreTask(() -> {
            final LyricsStore.SaveOutcome outcome = LyricsStore.save(host, smb, song, existing, payload);
            viewer.postUi(() -> onSaved(outcome, payload));
        });
    }

    private void onSaved(LyricsStore.SaveOutcome outcome, List<Lyrics.Line> payload) {
        if (getVisibility() != VISIBLE) return;
        android.util.Log.w("SmbPlayerLyrics", "save ok=" + outcome.ok + " message=" + outcome.message);
        saving = false;
        if (outcome.ok) {
            dirty = false;
            existingLrc = payload.isEmpty() ? null : outcome.lrcEntry;
            embeddedPresent = !payload.isEmpty();
            viewer.registerSidecar(existingLrc);
            viewer.onLyricsSaved(payload, existingLrc);
        } else if (outcome.lrcEntry != null) {
            existingLrc = outcome.lrcEntry;
            viewer.registerSidecar(existingLrc);
        }
        updateSource();
        refreshAfterEdit();
        Toast.makeText(host, outcome.message, Toast.LENGTH_LONG).show();
        boolean closeNow = outcome.ok && saveThenClose;
        saveThenClose = false;
        if (closeNow) { viewer.closeLyricsManager(); return; }
        if (!outcome.ok && statusView != null) statusView.setText("保存失败");
        focusFallback();
    }

    /** After a dialog or a busy state, D-pad users must get the ring back; touch users are left alone. */
    private void focusFallback() {
        if (getVisibility() != VISIBLE || host == null || host.getWindow() == null) return;
        if (host.getWindow().getDecorView().isInTouchMode()) return;
        View current = host.getCurrentFocus();
        if (current != null && isInside(current)) return;
        View target = listView != null && listView.getVisibility() == VISIBLE && !lines.isEmpty() ? listView : firstAction();
        if (target == null || !target.isEnabled() || !target.isFocusable()) target = saveButton;
        if (target != null && target.isEnabled() && target.isFocusable()) target.requestFocus();
    }

    private boolean isInside(View view) {
        for (View current = view; current != null; ) {
            if (current == this) return true;
            if (!(current.getParent() instanceof View)) return false;
            current = (View) current.getParent();
        }
        return false;
    }

    private void updateSource() {
        if (sourceView == null) return;
        String file = existingLrc != null ? existingLrc.name : "未创建（保存时新建）";
        sourceView.setText("文件歌词：" + file + "    ·    内嵌标签：" + (embeddedPresent ? "有歌词" : "无歌词"));
    }

    // ------------------------------------------------------------------ text input dialog helpers

    private EditText inputField(String value) {
        EditText input = new EditText(host);
        input.setSingleLine(true);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        input.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_ACTION_DONE);
        input.setText(value);
        input.setTextSize(21);
        input.setTextColor(Color.WHITE);
        android.graphics.drawable.StateListDrawable background = new android.graphics.drawable.StateListDrawable();
        background.addState(new int[] {android.R.attr.state_focused}, host.buttonBackground(0xff2a3335, MainActivity.ACCENT));
        background.addState(new int[] {}, host.buttonBackground(0xff181818, 0xff464646));
        input.setBackground(background);
        input.setPadding(host.dp(10), host.dp(6), host.dp(10), host.dp(6));
        input.setMinHeight(host.dp(44));
        return input;
    }

    private LinearLayout wrapInput(EditText input) {
        LinearLayout form = new LinearLayout(host);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(host.dp(16), host.dp(8), host.dp(16), 0);
        form.addView(input, new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT));
        return form;
    }

    private void focusInput(AlertDialog dialog, EditText input) {
        input.requestFocus();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        input.postDelayed(() -> {
            InputMethodManager imm = (InputMethodManager) host.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && dialog.isShowing()) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        }, 160);
    }
}