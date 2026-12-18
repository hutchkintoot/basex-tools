package io.github.hutchkintoot.basex.lsp;

import io.github.hutchkintoot.basex.core.Workspace.Module;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.InsertTextFormat;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

/** Conversions between offsets and LSP positions (UTF-16 columns). */
final class LspUtil {
    private LspUtil() {
    }

    static Position pos(Module m, int offset) {
        return new Position(m.lines.line(offset), m.lines.column(offset));
    }

    static Range range(Module m, int start, int end) {
        return new Range(pos(m, start), pos(m, Math.max(start, end)));
    }

    static int offset(Module m, Position p) {
        return m.lines.offset(p.getLine(), p.getCharacter());
    }

    /** Rewrites a snippet completion as plain text, for clients without snippet support. */
    static void toPlainText(CompletionItem ci) {
        if (ci.getInsertTextFormat() != InsertTextFormat.Snippet) return;
        if (ci.getInsertText() != null) ci.setInsertText(snippetToPlain(ci.getInsertText()));
        if (ci.getTextEdit() != null && ci.getTextEdit().isLeft()) {
            var te = ci.getTextEdit().getLeft();
            te.setNewText(snippetToPlain(te.getNewText()));
        }
        ci.setInsertTextFormat(InsertTextFormat.PlainText);
    }

    /** Drops tab stops ({@code $1}, {@code $0}), keeps placeholder defaults ({@code ${1:x}} → x), unescapes. */
    static String snippetToPlain(String s) {
        StringBuilder out = new StringBuilder(s.length());
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length() && "$}\\".indexOf(s.charAt(i + 1)) >= 0) {
                out.append(s.charAt(++i));
            } else if (c == '$' && i + 1 < s.length() && Character.isDigit(s.charAt(i + 1))) {
                while (i + 1 < s.length() && Character.isDigit(s.charAt(i + 1))) i++;
            } else if (c == '$' && i + 1 < s.length() && s.charAt(i + 1) == '{') {
                int j = i + 2;
                while (j < s.length() && Character.isDigit(s.charAt(j))) j++;
                if (j < s.length() && s.charAt(j) == ':') j++;
                i = j - 1; // the default text follows; its closing brace is dropped below
                depth++;
            } else if (c == '}' && depth > 0) {
                depth--;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** A file for display: relative to the module if nearby, else absolute with ~ for the home folder. */
    static String displayPath(java.net.URI from, java.net.URI to) {
        String rel = Completer.relative(from, to);
        if (!rel.startsWith("../../")) return rel;
        String abs = to.getPath();
        String home = System.getProperty("user.home");
        return home != null && abs.startsWith(home + "/") ? "~" + abs.substring(home.length()) : abs;
    }

    /** An xqDoc comment as Markdown: the description, then the @tags as a list. */
    static String xqdoc(String doc) {
        StringBuilder text = new StringBuilder();
        StringBuilder tags = new StringBuilder();
        for (String line : doc.split("\\R")) {
            String l = line.strip();
            if (l.startsWith("@")) {
                int sp = l.indexOf(' ');
                String tag = sp < 0 ? l : l.substring(0, sp);
                String rest = sp < 0 ? "" : l.substring(sp).strip();
                tags.append("- *").append(tag).append("* ").append(rest).append('\n');
            } else if (!tags.isEmpty()) {
                tags.setLength(tags.length() - 1);
                tags.append(' ').append(l).append('\n'); // continuation of the previous tag
            } else {
                text.append(line).append('\n');
            }
        }
        String out = text.toString().strip();
        if (!tags.isEmpty()) out = (out.isEmpty() ? "" : out + "\n\n") + tags.toString().strip();
        return out;
    }
}
