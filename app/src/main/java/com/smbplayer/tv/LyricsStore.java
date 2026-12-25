// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (c) 2026 smbplayer contributors
package com.smbplayer.tv;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import jcifs.CIFSContext;
import jcifs.smb.SmbFile;
import jcifs.smb.SmbFileOutputStream;
import jcifs.smb.SmbRandomAccessFile;

/**
 * Saves edited lyrics to the sidecar .lrc file and to the audio file's own tag so both always
 * carry the same text. MP3 keeps its ID3v2 frames (cover art etc.) and swaps USLT/SYLT;
 * FLAC rewrites the LYRICS entry inside VORBIS_COMMENT. When the existing tag has enough
 * padding only the tag area is patched in place; otherwise the file is rewritten through a
 * backup and restored if verification fails.
 */
final class LyricsStore {
    private static final int MAX_TAG = 32 * 1024 * 1024;

    private LyricsStore() {}

    static final class SaveOutcome {
        final boolean ok;
        final String message;
        final MainActivity.Entry lrcEntry;
        SaveOutcome(boolean ok, String message, MainActivity.Entry lrcEntry) {
            this.ok = ok; this.message = message; this.lrcEntry = lrcEntry;
        }
    }

    /** Standard LRC text: one "[mm:ss.xx]text" row per line, UTF-8. */
    static String format(List<Lyrics.Line> lines) {
        StringBuilder out = new StringBuilder();
        for (Lyrics.Line line : lines) {
            long ms = Math.max(0, line.millis);
            out.append('[').append(two(ms / 60000)).append(':').append(two((ms / 1000) % 60))
                    .append('.').append(two((ms % 1000) / 10)).append(']');
            String text = line.text == null ? "" : line.text.replace('\n', ' ').replace('\r', ' ');
            out.append(text).append('\n');
        }
        return out.toString();
    }

    private static String two(long value) { return value < 10 ? "0" + value : String.valueOf(value); }

    /**
     * Writes both targets. An empty list means "delete the lyrics": the .lrc is removed and the
     * embedded lyrics are cleared. The .lrc is written first so a tag failure still leaves the
     * edit on disk and the message says so.
     */
    static SaveOutcome save(Context context, CIFSContext smb, MainActivity.Entry song,
                            MainActivity.Entry existingLrc, List<Lyrics.Line> lines) {
        boolean deleteAll = lines == null || lines.isEmpty();
        ContentResolver resolver = context.getContentResolver();
        String stem = stemOf(song.name);
        String lrcText = deleteAll ? null : format(lines);
        MainActivity.Entry lrcEntry = existingLrc;
        try {
            if (deleteAll) {
                if (existingLrc != null) { deleteSidecar(resolver, smb, song, existingLrc); lrcEntry = null; }
            } else {
                if (existingLrc != null) {
                    try {
                        byte[] old = readSmall(open(context, smb, existingLrc));
                        if (old != null) writeSidecar(context, smb, song, null, stem + ".lrc.bak", old, true);
                    } catch (Exception ignored) {}
                }
                lrcEntry = writeSidecar(context, smb, song, existingLrc, stem + ".lrc",
                        lrcText.getBytes(StandardCharsets.UTF_8), false);
            }
        } catch (Exception error) {
            return new SaveOutcome(false, "保存 .lrc 失败：" + describe(error), existingLrc);
        }
        try {
            TagOutcome tag = updateTag(context, smb, song, deleteAll ? Collections.<Lyrics.Line>emptyList() : lines);
            if (tag.written) {
                return new SaveOutcome(true, deleteAll ? "已删除 .lrc 并清空音频标签" : "已保存 .lrc 并写入音频标签", lrcEntry);
            }
            return new SaveOutcome(true, (deleteAll ? "已删除 .lrc；" : "已保存 .lrc；") + tag.note, lrcEntry);
        } catch (Exception error) {
            return new SaveOutcome(false, (deleteAll ? "已删除 .lrc，但" : "已保存 .lrc，但") + "写入音频标签失败：" + describe(error), lrcEntry);
        }
    }

    static String stemOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String describe(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isEmpty() ? error.getClass().getSimpleName() : message;
    }

    // ------------------------------------------------------------------ sidecar .lrc

    private static MainActivity.Entry writeSidecar(Context context, CIFSContext smb, MainActivity.Entry song,
                                                    MainActivity.Entry existing, String name, byte[] bytes, boolean backup) throws IOException {
        if (song.url.startsWith("smb://")) {
            if (smb == null) throw new IOException("SMB 未连接");
            String directory = song.url.substring(0, song.url.lastIndexOf('/') + 1);
            String targetUrl = existing != null ? existing.url : directory + name;
            SmbFile target = new SmbFile(targetUrl, smb);
            SmbFile temp = new SmbFile(directory + name + ".tmp", smb);
            if (temp.exists()) temp.delete();
            try (SmbFileOutputStream out = new SmbFileOutputStream(temp, false)) { out.write(bytes); }
            try (InputStream in = temp.getInputStream()) {
                byte[] check = readSmall(in);
                if (check == null || !Arrays.equals(check, bytes)) { temp.delete(); throw new IOException("写入校验不一致"); }
            }
            if (target.exists()) {
                try { temp.renameTo(target, true); }
                catch (Exception replaceError) { target.delete(); temp.renameTo(target, true); }
            } else {
                temp.renameTo(target, true);
            }
            if (!target.exists()) { temp.delete(); throw new IOException("无法替换目标文件"); }
            if (backup) return null;
            return existing != null ? existing : new MainActivity.Entry(name, target.getURL().toExternalForm(), false);
        }
        ContentResolver resolver = context.getContentResolver();
        Uri uri;
        if (existing != null) {
            uri = Uri.parse(existing.url);
        } else {
            uri = createLocalDocument(resolver, Uri.parse(song.url), name);
        }
        try (OutputStream out = resolver.openOutputStream(uri, "wt")) {
            if (out == null) throw new IOException("无法写入文件");
            out.write(bytes);
        }
        try (InputStream in = resolver.openInputStream(uri)) {
            byte[] check = in == null ? null : readSmall(in);
            if (check == null || !Arrays.equals(check, bytes)) throw new IOException("写入校验不一致");
        }
        if (backup) return null;
        return existing != null ? existing : new MainActivity.Entry(name, uri.toString(), false);
    }

    private static void deleteSidecar(ContentResolver resolver, CIFSContext smb, MainActivity.Entry song,
                                      MainActivity.Entry entry) throws IOException {
        if (song.url.startsWith("smb://")) {
            if (smb == null) throw new IOException("SMB 未连接");
            SmbFile file = new SmbFile(entry.url, smb);
            if (file.exists()) {
                file.delete();
                // A fresh handle: the deleted object may still report its cached attributes as existing.
                if (new SmbFile(entry.url, smb).exists()) throw new IOException("无法删除 " + entry.name);
            }
            return;
        }
        try {
            if (!DocumentsContract.deleteDocument(resolver, Uri.parse(entry.url))) throw new IOException("无法删除 " + entry.name);
        } catch (java.io.FileNotFoundException ignored) {}
    }

    /** Finds or creates a document next to the audio file (same SAF tree). */
    private static Uri createLocalDocument(ContentResolver resolver, Uri songUri, String name) throws IOException {
        Uri parent = parentDocumentUri(songUri);
        Uri existing = findChild(resolver, parent, name);
        if (existing != null) return existing;
        Uri created = null;
        try { created = DocumentsContract.createDocument(resolver, parent, "text/plain", name); } catch (Exception ignored) {}
        if (created == null) {
            Uri root = DocumentsContract.buildDocumentUriUsingTree(songUri, DocumentsContract.getTreeDocumentId(songUri));
            if (!root.equals(parent)) {
                existing = findChild(resolver, root, name);
                if (existing != null) return existing;
                try { created = DocumentsContract.createDocument(resolver, root, "text/plain", name); } catch (Exception ignored) {}
            }
        }
        if (created == null) throw new IOException("无法在歌曲目录中创建文件（请确认存储写入权限）");
        return created;
    }

    private static Uri parentDocumentUri(Uri documentUri) {
        try {
            String docId = DocumentsContract.getDocumentId(documentUri);
            int slash = docId.lastIndexOf('/');
            if (slash > 0) return DocumentsContract.buildDocumentUriUsingTree(documentUri, docId.substring(0, slash));
        } catch (Exception ignored) {}
        return DocumentsContract.buildDocumentUriUsingTree(documentUri, DocumentsContract.getTreeDocumentId(documentUri));
    }

    private static Uri findChild(ContentResolver resolver, Uri parent, String name) {
        try {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent));
            try (Cursor cursor = resolver.query(children, new String[] {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                if (cursor == null) return null;
                while (cursor.moveToNext()) {
                    if (name.equals(cursor.getString(1))) return DocumentsContract.buildDocumentUriUsingTree(parent, cursor.getString(0));
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static byte[] readSmall(InputStream input) throws IOException {
        if (input == null) return null;
        try (InputStream in = input; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (out.size() + read > 4 * 1024 * 1024) return null;
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static InputStream open(Context context, CIFSContext smb, MainActivity.Entry entry) throws IOException {
        if (entry.url.startsWith("smb://")) {
            if (smb == null) throw new IOException("SMB 未连接");
            return openSmb(new SmbFile(entry.url, smb));
        }
        InputStream in = context.getContentResolver().openInputStream(Uri.parse(entry.url));
        if (in == null) throw new IOException("无法读取文件");
        return in;
    }

    private static InputStream openSmb(final SmbFile file) throws IOException {
        return new FilterInputStream(file.openInputStream()) {
            @Override public void close() throws IOException { try { super.close(); } finally { file.close(); } }
        };
    }

    // ------------------------------------------------------------------ tag updates

    private static final class TagOutcome {
        final boolean written;
        final String note;
        TagOutcome(boolean written, String note) { this.written = written; this.note = note; }
        static TagOutcome done() { return new TagOutcome(true, null); }
        static TagOutcome skipped(String note) { return new TagOutcome(false, note); }
    }

    private interface Access extends Closeable {
        long length() throws IOException;
        void readAt(long pos, byte[] buffer, int off, int len) throws IOException;
        void writeAt(long pos, byte[] buffer, int off, int len) throws IOException;
        InputStream stream() throws IOException;
    }

    private static final class SmbAccess implements Access {
        private final SmbFile file;
        private final SmbRandomAccessFile handle;
        SmbAccess(SmbFile file) throws IOException {
            this.file = file;
            this.handle = new SmbRandomAccessFile(file, "rw");
        }
        @Override public long length() throws IOException { return handle.length(); }
        @Override public void readAt(long pos, byte[] buffer, int off, int len) throws IOException {
            handle.seek(pos); handle.readFully(buffer, off, len);
        }
        @Override public void writeAt(long pos, byte[] buffer, int off, int len) throws IOException {
            handle.seek(pos); handle.write(buffer, off, len);
        }
        @Override public InputStream stream() throws IOException { return file.openInputStream(); }
        @Override public void close() throws IOException { handle.close(); }
    }

    private static final class LocalAccess implements Access {
        private final ContentResolver resolver;
        private final Uri uri;
        private final ParcelFileDescriptor descriptor;
        private final FileChannel reader, writer;
        LocalAccess(ContentResolver resolver, Uri uri) throws IOException {
            this.resolver = resolver; this.uri = uri;
            this.descriptor = resolver.openFileDescriptor(uri, "rw");
            if (descriptor == null) throw new IOException("无法打开音频文件");
            this.reader = new java.io.FileInputStream(descriptor.getFileDescriptor()).getChannel();
            this.writer = new java.io.FileOutputStream(descriptor.getFileDescriptor()).getChannel();
        }
        @Override public long length() throws IOException {
            long stat = descriptor.getStatSize();
            return stat >= 0 ? stat : writer.size();
        }
        @Override public void readAt(long pos, byte[] buffer, int off, int len) throws IOException {
            ByteBuffer target = ByteBuffer.wrap(buffer, off, len);
            while (target.hasRemaining()) {
                int read = reader.read(target, pos);
                if (read < 0) throw new EOFException("音频文件比预期短");
                pos += read;
            }
        }
        @Override public void writeAt(long pos, byte[] buffer, int off, int len) throws IOException {
            ByteBuffer source = ByteBuffer.wrap(buffer, off, len);
            while (source.hasRemaining()) {
                int written = writer.write(source, pos);
                if (written <= 0) throw new IOException("写入音频文件失败");
                pos += written;
            }
        }
        @Override public InputStream stream() throws IOException { return resolver.openInputStream(uri); }
        @Override public void close() throws IOException { descriptor.close(); }
    }

    private static Access openAccess(Context context, CIFSContext smb, MainActivity.Entry song) throws IOException {
        if (song.url.startsWith("smb://")) {
            if (smb == null) throw new IOException("SMB 未连接");
            return new SmbAccess(new SmbFile(song.url, smb));
        }
        return new LocalAccess(context.getContentResolver(), Uri.parse(song.url));
    }

    private static TagOutcome updateTag(Context context, CIFSContext smb, MainActivity.Entry song,
                                        List<Lyrics.Line> lines) throws IOException {
        byte[] head = new byte[10];
        int got;
        try (InputStream probe = open(context, smb, song)) { got = readUpTo(probe, head, 0, head.length); }
        if (got < 4) throw new IOException("音频文件过短");
        if (head[0] == 'I' && head[1] == 'D' && head[2] == '3') {
            int major = head[3] & 0xff, flags = head[5] & 0xff;
            if (major < 3 || flags != 0) return TagOutcome.skipped("该 MP3 的 ID3 标签结构较特殊，未改写音频标签");
            int size = syncSafe(head, 6);
            if (size <= 0 || size > MAX_TAG) return TagOutcome.skipped("该 MP3 的标签过大，未改写音频标签");
            byte[] body = new byte[size];
            try (InputStream in = open(context, smb, song)) {
                if (readUpTo(in, new byte[10], 0, 10) != 10) throw new IOException("无法读取音频标签");
                readFully(in, body, 0, size);
            }
            byte[] newTag = rebuildId3(major, body, lines);
            byte[] oldFull = new byte[10 + size];
            System.arraycopy(head, 0, oldFull, 0, 10);
            System.arraycopy(body, 0, oldFull, 10, size);
            if (newTag.length == oldFull.length) {
                patchHead(context, smb, song, oldFull, newTag, lines);
                return TagOutcome.done();
            }
            growRewrite(context, smb, song, 10L + size, newTag, lines);
            return TagOutcome.done();
        }
        if (head[0] == 'f' && head[1] == 'L' && head[2] == 'a' && head[3] == 'C') {
            return rewriteFlac(context, smb, song, lines);
        }
        if ((head[0] & 0xff) == 0xff && (head[1] & 0xe0) == 0xe0) {
            if (lines.isEmpty()) return TagOutcome.skipped("音频本来没有内嵌歌词");
            byte[] fresh = rebuildId3(4, new byte[0], lines);
            growRewrite(context, smb, song, 0L, fresh, lines);
            return TagOutcome.done();
        }
        return TagOutcome.skipped("此音频格式不支持内嵌歌词");
    }

    /** Rewrites only the tag area (same total size, audio bytes untouched) and rolls back on mismatch. */
    private static void patchHead(Context context, CIFSContext smb, MainActivity.Entry song,
                                  byte[] oldBytes, byte[] newBytes, List<Lyrics.Line> lines) throws IOException {
        try (Access access = openAccess(context, smb, song)) {
            access.writeAt(0, newBytes, 0, newBytes.length);
            boolean ok;
            try (InputStream in = access.stream()) { ok = verifyLyrics(in, lines); }
            if (!ok) {
                try { access.writeAt(0, oldBytes, 0, oldBytes.length); } catch (Exception ignored) {}
                throw new IOException("标签写入校验失败，已还原");
            }
        }
    }

    /**
     * Full rewrite for when the tag grows past its padding: a backup copy is made first, the new
     * header is written with the untouched payload, then the result is verified and the backup
     * removed (or restored on failure).
     */
    private static void growRewrite(Context context, CIFSContext smb, MainActivity.Entry song,
                                    long oldPayloadStart, byte[] newHead, List<Lyrics.Line> lines) throws IOException {
        if (song.url.startsWith("smb://")) {
            if (smb == null) throw new IOException("SMB 未连接");
            String directory = song.url.substring(0, song.url.lastIndexOf('/') + 1);
            SmbFile original = new SmbFile(song.url, smb);
            SmbFile temp = new SmbFile(directory + song.name + ".lyrtmp", smb);
            // A unique backup name: a backup from an earlier save may still be pending deletion while playback keeps the old handle.
            SmbFile backup = new SmbFile(directory + song.name + "." + System.currentTimeMillis() + ".lyrbak", smb);
            try {
                original.renameTo(backup, true);
                if (!backup.exists() || original.exists()) throw new IOException("无法备份原音频文件");
            } catch (IOException error) {
                throw error;
            }
            try {
                try (InputStream in = openSmb(backup); OutputStream out = new SmbFileOutputStream(temp, false)) {
                    skipFully(in, oldPayloadStart);
                    out.write(newHead);
                    copy(in, out);
                }
                try (InputStream in = temp.getInputStream()) {
                    if (!verifyLyrics(in, lines)) throw new IOException("音频标签写入校验失败");
                }
                temp.renameTo(original, true);
                if (!original.exists()) throw new IOException("无法替换音频文件");
                try (InputStream in = open(context, smb, song)) {
                    if (!verifyLyrics(in, lines)) throw new IOException("替换后校验失败");
                }
                backup.delete();
            } catch (IOException error) {
                try {
                    SmbFile current = new SmbFile(song.url, smb);
                    if (current.exists()) current.delete();
                    if (backup.exists()) backup.renameTo(new SmbFile(song.url, smb), true);
                } catch (Exception ignored) {}
                try { if (temp.exists()) temp.delete(); } catch (Exception ignored) {}
                throw error;
            }
            return;
        }
        Context app = context;
        File backup = new File(app.getCacheDir(), "lyrics_tag_backup.tmp");
        try (InputStream in = open(context, smb, song); OutputStream out = new java.io.FileOutputStream(backup)) { copy(in, out); }
        try {
            Uri uri = Uri.parse(song.url);
            try (InputStream in = new java.io.FileInputStream(backup);
                 OutputStream out = app.getContentResolver().openOutputStream(uri, "wt")) {
                if (out == null) throw new IOException("无法写入音频文件");
                skipFully(in, oldPayloadStart);
                out.write(newHead);
                copy(in, out);
            }
            try (InputStream in = open(context, smb, song)) {
                if (!verifyLyrics(in, lines)) throw new IOException("音频标签写入校验失败");
            }
            backup.delete();
        } catch (IOException error) {
            try (InputStream in = new java.io.FileInputStream(backup);
                 OutputStream out = app.getContentResolver().openOutputStream(Uri.parse(song.url), "wt")) {
                if (out != null) copy(in, out);
            } catch (Exception ignored) {}
            backup.delete();
            throw error;
        }
    }

    // ------------------------------------------------------------------ MP3 ID3v2

    private static byte[] rebuildId3(int major, byte[] body, List<Lyrics.Line> lines) {
        List<byte[]> kept = new ArrayList<>();
        int keptLength = 0;
        for (int pos = 0; pos + 10 <= body.length; ) {
            if (body[pos] == 0) break;
            String id = new String(body, pos, 4, StandardCharsets.ISO_8859_1);
            if (!validFrameId(id)) break;
            int size = major >= 4 ? syncSafe(body, pos + 4)
                    : ((body[pos + 4] & 0xff) << 24) | ((body[pos + 5] & 0xff) << 16) | ((body[pos + 6] & 0xff) << 8) | (body[pos + 7] & 0xff);
            if (size <= 0 || pos + 10 + size > body.length) break;
            if (!"SYLT".equals(id) && !"USLT".equals(id)) {
                byte[] frame = Arrays.copyOfRange(body, pos, pos + 10 + size);
                kept.add(frame);
                keptLength += frame.length;
            }
            pos += 10 + size;
        }
        byte[] uslt = lines.isEmpty() ? null : usltFrame(major, format(lines));
        int framesLength = keptLength + (uslt == null ? 0 : uslt.length);
        int oldTotal = 10 + body.length;
        int newBody, padding;
        if (oldTotal >= 10 + framesLength) {
            newBody = oldTotal - 10;
            padding = newBody - framesLength;
        } else {
            padding = 1024;
            newBody = framesLength + padding;
        }
        byte[] tag = new byte[10 + newBody];
        tag[0] = 'I'; tag[1] = 'D'; tag[2] = '3';
        tag[3] = (byte) major; tag[4] = 0; tag[5] = 0;
        writeSyncSafe(tag, 6, newBody);
        int at = 10;
        for (byte[] frame : kept) { System.arraycopy(frame, 0, tag, at, frame.length); at += frame.length; }
        if (uslt != null) { System.arraycopy(uslt, 0, tag, at, uslt.length); at += uslt.length; }
        return tag;
    }

    private static boolean validFrameId(String id) {
        for (int i = 0; i < 4; i++) {
            char c = id.charAt(i);
            if (!(c >= 'A' && c <= 'Z') && !(c >= '0' && c <= '9')) return false;
        }
        return true;
    }

    /** USLT frame: UTF-8 for ID3v2.4, UTF-16 with BOM for ID3v2.3, empty descriptor. */
    private static byte[] usltFrame(int major, String text) {
        byte[] encoded;
        byte[] payload;
        if (major >= 4) {
            encoded = text.getBytes(StandardCharsets.UTF_8);
            payload = new byte[5 + encoded.length];
            payload[0] = 3;
        } else {
            // ID3v2.3: descriptor is BOM + empty terminator, then the text carries its own BOM.
            encoded = text.getBytes(StandardCharsets.UTF_16LE);
            payload = new byte[10 + encoded.length];
            payload[0] = 1;
            payload[4] = (byte) 0xff; payload[5] = (byte) 0xfe;
            payload[6] = 0; payload[7] = 0;
            payload[8] = (byte) 0xff; payload[9] = (byte) 0xfe;
        }
        payload[1] = 'c'; payload[2] = 'h'; payload[3] = 'i';
        System.arraycopy(encoded, 0, payload, payload.length - encoded.length, encoded.length);
        byte[] frame = new byte[10 + payload.length];
        frame[0] = 'U'; frame[1] = 'S'; frame[2] = 'L'; frame[3] = 'T';
        if (major >= 4) writeSyncSafe(frame, 4, payload.length);
        else {
            frame[4] = (byte) (payload.length >>> 24); frame[5] = (byte) (payload.length >>> 16);
            frame[6] = (byte) (payload.length >>> 8); frame[7] = (byte) payload.length;
        }
        System.arraycopy(payload, 0, frame, 10, payload.length);
        return frame;
    }

    // ------------------------------------------------------------------ FLAC

    private static TagOutcome rewriteFlac(Context context, CIFSContext smb, MainActivity.Entry song,
                                          List<Lyrics.Line> lines) throws IOException {
        String lrc = lines.isEmpty() ? null : format(lines);
        List<FlacBlock> blocks = new ArrayList<>();
        int oldMetaTotal = 0;
        try (InputStream in = open(context, smb, song)) {
            if (readUpTo(in, new byte[4], 0, 4) != 4) throw new IOException("无法读取音频文件");
            while (true) {
                byte[] header = new byte[4];
                readFully(in, header, 0, 4);
                boolean last = (header[0] & 0x80) != 0;
                int type = header[0] & 0x7f;
                int length = ((header[1] & 0xff) << 16) | ((header[2] & 0xff) << 8) | (header[3] & 0xff);
                if (oldMetaTotal + 4 + length > MAX_TAG) throw new IOException("音频标签过大");
                byte[] data = new byte[type == 1 ? 0 : length];
                if (type == 1) skipFully(in, length); else readFully(in, data, 0, length);
                blocks.add(new FlacBlock(type, data, length));
                oldMetaTotal += 4 + length;
                if (last) break;
            }
        }
        FlacBlock comment = null;
        for (FlacBlock block : blocks) if (block.type == 4) comment = block;
        byte[] newComment = vorbisComment(comment == null ? null : comment.data, lrc);
        List<FlacBlock> updated = new ArrayList<>();
        boolean hadComment = false;
        for (FlacBlock block : blocks) {
            if (block.type == 1) continue;
            if (block.type == 4) { updated.add(new FlacBlock(4, newComment, newComment.length)); hadComment = true; }
            else updated.add(block);
        }
        if (!hadComment) updated.add(new FlacBlock(4, newComment, newComment.length));
        int baseLength = 0;
        for (FlacBlock block : updated) baseLength += 4 + block.data.length;
        int padding;
        boolean inPlace;
        if (oldMetaTotal >= baseLength + 4) { padding = oldMetaTotal - baseLength - 4; inPlace = true; }
        else { padding = 1024; inPlace = false; }
        int newMetaTotal = baseLength + 4 + padding;
        byte[] meta = new byte[newMetaTotal];
        int at = 0;
        for (FlacBlock block : updated) {
            meta[at++] = (byte) block.type;
            meta[at++] = (byte) (block.data.length >>> 16); meta[at++] = (byte) (block.data.length >>> 8); meta[at++] = (byte) block.data.length;
            System.arraycopy(block.data, 0, meta, at, block.data.length); at += block.data.length;
        }
        meta[at++] = (byte) (0x80 | 1);
        meta[at++] = (byte) (padding >>> 16); meta[at++] = (byte) (padding >>> 8); meta[at++] = (byte) padding;
        if (inPlace) {
            byte[] oldMeta;
            try (InputStream in = open(context, smb, song)) {
                skipFully(in, 4);
                oldMeta = new byte[oldMetaTotal];
                readFully(in, oldMeta, 0, oldMetaTotal);
            }
            try (Access access = openAccess(context, smb, song)) {
                access.writeAt(4, meta, 0, meta.length);
                boolean ok;
                try (InputStream in = access.stream()) { ok = verifyLyrics(in, lines); }
                if (!ok) {
                    try { access.writeAt(4, oldMeta, 0, oldMeta.length); } catch (Exception ignored) {}
                    throw new IOException("标签写入校验失败，已还原");
                }
            }
            return TagOutcome.done();
        }
        byte[] head = new byte[4 + meta.length];
        head[0] = 'f'; head[1] = 'L'; head[2] = 'a'; head[3] = 'C';
        System.arraycopy(meta, 0, head, 4, meta.length);
        growRewrite(context, smb, song, 4L + oldMetaTotal, head, lines);
        return TagOutcome.done();
    }

    private static final class FlacBlock {
        final int type;
        final byte[] data;
        FlacBlock(int type, byte[] data, int ignoredLength) { this.type = type; this.data = data; }
    }

    private static byte[] vorbisComment(byte[] old, String lrc) throws IOException {
        String vendor;
        List<String> entries = new ArrayList<>();
        if (old == null) {
            vendor = "smbplayer";
        } else {
            ByteBuffer buffer = ByteBuffer.wrap(old).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            if (buffer.remaining() < 4) throw new IOException("VORBIS_COMMENT 结构损坏");
            int vendorLength = buffer.getInt();
            if (vendorLength < 0 || vendorLength > buffer.remaining()) throw new IOException("VORBIS_COMMENT 结构损坏");
            byte[] vendorBytes = new byte[vendorLength];
            buffer.get(vendorBytes);
            vendor = new String(vendorBytes, StandardCharsets.UTF_8);
            if (buffer.remaining() < 4) throw new IOException("VORBIS_COMMENT 结构损坏");
            int count = buffer.getInt();
            if (count < 0) throw new IOException("VORBIS_COMMENT 结构损坏");
            for (int i = 0; i < count && buffer.remaining() >= 4; i++) {
                int length = buffer.getInt();
                if (length < 0 || length > buffer.remaining()) break;
                byte[] value = new byte[length];
                buffer.get(value);
                String pair = new String(value, StandardCharsets.UTF_8);
                int equals = pair.indexOf('=');
                if (equals > 0) {
                    String key = pair.substring(0, equals).toUpperCase(Locale.ROOT);
                    if ("LYRICS".equals(key) || "UNSYNCEDLYRICS".equals(key) || "SYNCEDLYRICS".equals(key)) continue;
                }
                entries.add(pair);
            }
        }
        if (lrc != null) entries.add("LYRICS=" + lrc);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] vendorBytes = vendor.getBytes(StandardCharsets.UTF_8);
        writeLittleEndian(out, vendorBytes.length);
        out.write(vendorBytes);
        writeLittleEndian(out, entries.size());
        for (String entry : entries) {
            byte[] bytes = entry.getBytes(StandardCharsets.UTF_8);
            writeLittleEndian(out, bytes.length);
            out.write(bytes);
        }
        return out.toByteArray();
    }

    private static void writeLittleEndian(ByteArrayOutputStream out, int value) {
        out.write(value & 0xff); out.write((value >>> 8) & 0xff); out.write((value >>> 16) & 0xff); out.write((value >>> 24) & 0xff);
    }

    // ------------------------------------------------------------------ checks and streams

    private static boolean verifyLyrics(InputStream in, List<Lyrics.Line> expected) {
        try {
            EmbeddedLyrics.Result result = EmbeddedLyrics.read(in);
            if (expected.isEmpty()) return result == null || result.isEmpty();
            if (result == null || !result.synced || result.lines.size() != expected.size()) return false;
            for (int i = 0; i < expected.size(); i++) {
                Lyrics.Line want = expected.get(i), got = result.lines.get(i);
                if (want.millis != got.millis || !want.text.equals(got.text)) return false;
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static int syncSafe(byte[] data, int offset) {
        return ((data[offset] & 0x7f) << 21) | ((data[offset + 1] & 0x7f) << 14)
                | ((data[offset + 2] & 0x7f) << 7) | (data[offset + 3] & 0x7f);
    }

    private static void writeSyncSafe(byte[] data, int offset, int value) {
        data[offset] = (byte) ((value >>> 21) & 0x7f);
        data[offset + 1] = (byte) ((value >>> 14) & 0x7f);
        data[offset + 2] = (byte) ((value >>> 7) & 0x7f);
        data[offset + 3] = (byte) (value & 0x7f);
    }

    private static int readUpTo(InputStream in, byte[] buffer, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int read = in.read(buffer, off + total, len - total);
            if (read < 0) break;
            total += read;
        }
        return total;
    }

    private static void readFully(InputStream in, byte[] buffer, int off, int len) throws IOException {
        if (readUpTo(in, buffer, off, len) != len) throw new EOFException("文件比预期短");
    }

    private static void skipFully(InputStream in, long count) throws IOException {
        long left = count;
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped <= 0) {
                if (in.read() < 0) throw new EOFException("文件比预期短");
                skipped = 1;
            }
            left -= skipped;
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
    }
}