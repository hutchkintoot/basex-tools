package io.github.hutchkintoot.basex.core;

import java.util.Arrays;

/** Line starts of a text, for converting between offsets and line/column positions. */
public final class LineIndex {
    private final String text;
    private final int[] starts;

    public LineIndex(String text) {
        this.text = text;
        int[] st = new int[16];
        int count = 0;
        st[count++] = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' || (c == '\r' && (i + 1 >= text.length() || text.charAt(i + 1) != '\n'))) {
                if (count == st.length) st = Arrays.copyOf(st, count * 2);
                st[count++] = i + 1;
            }
        }
        this.starts = Arrays.copyOf(st, count);
    }

    public int lineCount() {
        return starts.length;
    }

    /** 0-based line of an offset. */
    public int line(int offset) {
        int i = Arrays.binarySearch(starts, Math.max(0, Math.min(offset, text.length())));
        return i >= 0 ? i : -i - 2;
    }

    /** 0-based column, in UTF-16 code units (LSP's default), of an offset. */
    public int column(int offset) {
        offset = Math.max(0, Math.min(offset, text.length()));
        return offset - starts[line(offset)];
    }

    public int lineStart(int line0) {
        return starts[Math.max(0, Math.min(line0, starts.length - 1))];
    }

    /** End of the line's content, before its line break. */
    public int lineEnd(int line0) {
        int end = line0 + 1 < starts.length ? starts[line0 + 1] : text.length();
        while (end > lineStart(line0) && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\r')) end--;
        return end;
    }

    /** Offset of a 0-based line and UTF-16 column, clamped to the line. */
    public int offset(int line0, int column) {
        if (line0 >= starts.length) return text.length();
        int ls = lineStart(line0);
        return Math.min(ls + Math.max(0, column), lineEnd(line0));
    }

    /** Offset of a 0-based line and a column counted in code points (as BaseX counts them), clamped to the line. */
    public int offsetOfCodePointColumn(int line0, int cpColumn) {
        if (line0 >= starts.length) return text.length();
        int ls = lineStart(line0);
        int le = lineEnd(line0);
        int cps = text.codePointCount(ls, le);
        if (cpColumn >= cps) return le;
        return text.offsetByCodePoints(ls, Math.max(0, cpColumn));
    }
}
