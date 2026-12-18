package io.github.hutchkintoot.basex.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * A tolerant XQuery 4.0 tokenizer. It never fails: unterminated strings, comments or constructors
 * run to the end of the text. It knows about direct XML constructors (their text content is skipped;
 * the expressions in their <code>{…}</code> are tokenized), string templates, string constructors,
 * nested comments and pragmas.
 */
public final class XqLexer {

    public enum Kind {
        /** A name: NCName, prefixed QName, {@code Q{uri}local}, or a wildcard name test such as {@code p:*}. */
        NAME,
        /** A variable reference or binding, {@code $name}, including the dollar sign. */
        VAR,
        /** A string literal or a literal part of a string template; {@link Token#value()} is its content. */
        STRING,
        NUMBER,
        /** Operators and delimiters. */
        PUNCT,
        COMMENT,
        PRAGMA,
        /** The element name in a direct element constructor's start or end tag. */
        XML_TAG,
        /** An attribute name in a direct element constructor. */
        XML_ATTR,
        /** Literal text in a direct constructor: element content or an attribute value outside its {…}. */
        XML_TEXT,
    }

    /** [start, end) offsets into the text. */
    public record Token(Kind kind, int start, int end, String text) {
        public boolean is(String s) {
            return text.equals(s);
        }

        public boolean isName(String s) {
            return kind == Kind.NAME && text.equals(s);
        }

        /** For STRING tokens: the content without the quotes, with doubled quotes and the predefined entities resolved. */
        public String value() {
            if (kind != Kind.STRING || text.isEmpty()) return text;
            char q = text.charAt(0);
            if (q != '"' && q != '\'') return text;
            String body = text.length() >= 2 && text.charAt(text.length() - 1) == q ? text.substring(1, text.length() - 1) : text.substring(1);
            body = body.replace(String.valueOf(q) + q, String.valueOf(q));
            if (body.indexOf('&') < 0) return body;
            return body.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
        }
    }

    /** Keywords after which an expression (and so a direct constructor) starts. */
    private static final Set<String> BEFORE_EXPR = Set.of(
            "return", "then", "else", "in", "satisfies", "and", "or", "div", "idiv", "mod", "to", "union",
            "intersect", "except", "where", "by", "eq", "ne", "lt", "le", "gt", "ge", "is", "otherwise",
            "node", "nodes", "with", "into", "before", "after", "modify", "select", "when");

    private static final String[] PUNCT3 = {"=!>", "=?>"};
    private static final String[] PUNCT2 = {"!=", "<=", ">=", "<<", ">>", "||", "//", "::", ":=", "..", "=>", "->", "??"};

    private final String s;
    private final int n;
    private int p;
    private final List<Token> out = new ArrayList<>();

    private XqLexer(String text) {
        this.s = text;
        this.n = text.length();
    }

    /** All tokens of the text, comments included, in order. */
    public static List<Token> tokenize(String text) {
        XqLexer lx = new XqLexer(text);
        lx.expr(false);
        return lx.out;
    }

    // ------------------------------------------------------------------ expressions

    /** Tokenizes expressions; with untilBrace, stops after the '}' that closes the current enclosed expression. */
    private void expr(boolean untilBrace) {
        int depth = 0;
        while (p < n) {
            char c = s.charAt(p);
            if (Character.isWhitespace(c)) {
                p++;
                continue;
            }
            int start = p;
            if (c == '(' && at(p + 1) == ':') {
                comment();
            } else if (c == '(' && at(p + 1) == '#') {
                int e = s.indexOf("#)", p + 2);
                p = e < 0 ? n : e + 2;
                add(Kind.PRAGMA, start);
            } else if (c == '"' || c == '\'') {
                string(c);
            } else if (c == '`') {
                if (s.startsWith("``[", p)) stringConstructor();
                else stringTemplate();
            } else if (c == '$') {
                p++;
                if (p < n && (isNameStart(s.codePointAt(p)) || s.startsWith("Q{", p))) {
                    name();
                    add(Kind.VAR, start);
                } else {
                    add(Kind.PUNCT, start);
                }
            } else if (Character.isDigit(c) || (c == '.' && Character.isDigit(at(p + 1)))) {
                number();
            } else if (s.startsWith("Q{", p) || isNameStart(s.codePointAt(p))) {
                name();
                add(Kind.NAME, start);
            } else if (c == '*' && at(p + 1) == ':' && p + 2 < n && isNameStart(s.codePointAt(p + 2))) {
                p += 2;
                ncName();
                add(Kind.NAME, start);
            } else if (c == '<' && constructorAllowed() && startsConstructor()) {
                constructor();
            } else if (c == '{') {
                p++;
                add(Kind.PUNCT, start);
                depth++;
            } else if (c == '}') {
                p++;
                add(Kind.PUNCT, start);
                if (depth == 0 && untilBrace) return;
                if (depth > 0) depth--;
            } else {
                punct();
            }
        }
    }

    private void comment() {
        int start = p;
        int level = 0;
        while (p < n) {
            if (s.startsWith("(:", p)) {
                level++;
                p += 2;
            } else if (s.startsWith(":)", p)) {
                level--;
                p += 2;
                if (level == 0) break;
            } else {
                p++;
            }
        }
        add(Kind.COMMENT, start);
    }

    private void string(char q) {
        int start = p++;
        while (p < n) {
            char c = s.charAt(p++);
            if (c == q) {
                if (at(p) == q) p++;
                else break;
            }
        }
        add(Kind.STRING, start);
    }

    /** {@code `text {expr} text`}: literal parts become STRING tokens. */
    private void stringTemplate() {
        int start = p++;
        while (p < n) {
            char c = s.charAt(p);
            if (c == '`') {
                if (at(p + 1) == '`') {
                    p += 2;
                    continue;
                }
                p++;
                break;
            }
            if ((c == '{' && at(p + 1) == '{') || (c == '}' && at(p + 1) == '}')) {
                p += 2;
                continue;
            }
            if (c == '{') {
                if (p > start) add(Kind.STRING, start);
                int b = p++;
                add(Kind.PUNCT, b);
                expr(true);
                start = p;
                continue;
            }
            p++;
        }
        if (p > start) add(Kind.STRING, start);
    }

    /** {@code ``[text `{expr}` text]``}. */
    private void stringConstructor() {
        int start = p;
        p += 3;
        while (p < n) {
            if (s.startsWith("]``", p)) {
                p += 3;
                break;
            }
            if (s.startsWith("`{", p)) {
                if (p > start) add(Kind.STRING, start);
                int b = ++p;
                p++;
                add(Kind.PUNCT, b);
                expr(true);
                start = p;
                if (at(p) == '`') p++;
                continue;
            }
            p++;
        }
        if (p > start) add(Kind.STRING, start);
    }

    private void number() {
        int start = p;
        if (s.startsWith("0x", p) || s.startsWith("0X", p) || s.startsWith("0b", p) || s.startsWith("0B", p)) {
            p += 2;
            while (p < n && (Character.isLetterOrDigit(s.charAt(p)) || s.charAt(p) == '_')) p++;
            add(Kind.NUMBER, start);
            return;
        }
        while (p < n && (Character.isDigit(s.charAt(p)) || s.charAt(p) == '_')) p++;
        if (at(p) == '.' && at(p + 1) != '.') {
            p++;
            while (p < n && (Character.isDigit(s.charAt(p)) || s.charAt(p) == '_')) p++;
        }
        if ((at(p) == 'e' || at(p) == 'E')) {
            int q = p + 1;
            if (at(q) == '+' || at(q) == '-') q++;
            if (Character.isDigit(at(q))) {
                p = q;
                while (p < n && Character.isDigit(s.charAt(p))) p++;
            }
        }
        add(Kind.NUMBER, start);
    }

    /** A QName, EQName or prefix:* at p. */
    private void name() {
        if (s.startsWith("Q{", p)) {
            int e = s.indexOf('}', p + 2);
            p = e < 0 ? n : e + 1;
            if (at(p) == '*') p++;
            else ncName();
            return;
        }
        ncName();
        if (at(p) == ':' && p + 1 < n) {
            if (isNameStart(s.codePointAt(p + 1))) {
                p++;
                ncName();
            } else if (at(p + 1) == '*' && at(p + 2) != ':') {
                p += 2;
            }
        }
    }

    private void ncName() {
        if (p < n && isNameStart(s.codePointAt(p))) p += Character.charCount(s.codePointAt(p));
        while (p < n && isNameChar(s.codePointAt(p))) p += Character.charCount(s.codePointAt(p));
    }

    private void punct() {
        int start = p;
        for (String op : PUNCT3) {
            if (s.startsWith(op, p)) {
                p += 3;
                add(Kind.PUNCT, start);
                return;
            }
        }
        for (String op : PUNCT2) {
            if (s.startsWith(op, p)) {
                p += 2;
                add(Kind.PUNCT, start);
                return;
            }
        }
        p += Character.charCount(s.codePointAt(p));
        add(Kind.PUNCT, start);
    }

    // ------------------------------------------------------------------ direct constructors

    /** Whether a '<' here starts a direct constructor rather than being a comparison. */
    private boolean constructorAllowed() {
        Token t = lastSignificant();
        if (t == null) return true;
        return switch (t.kind) {
            case VAR, NUMBER, STRING, XML_TAG -> false;
            case NAME -> BEFORE_EXPR.contains(t.text);
            case PUNCT -> !(t.is(")") || t.is("]") || t.is("}") || t.is(".") || t.is("..") || t.is("?") || t.is("*"));
            default -> true;
        };
    }

    private boolean startsConstructor() {
        if (s.startsWith("<!--", p)) return true;
        if (at(p + 1) == '?') return p + 2 < n && isNameStart(s.codePointAt(p + 2));
        return p + 1 < n && isNameStart(s.codePointAt(p + 1));
    }

    private void constructor() {
        if (s.startsWith("<!--", p)) {
            skipPast("-->");
        } else if (s.startsWith("<?", p)) {
            skipPast("?>");
        } else {
            element();
        }
    }

    private void skipPast(String end) {
        int e = s.indexOf(end, p);
        p = e < 0 ? n : e + end.length();
    }

    /** A direct element constructor at '<'. */
    private void element() {
        p++; // '<'
        int ns = p;
        name();
        add(Kind.XML_TAG, ns);
        // attributes
        while (p < n) {
            skipWs();
            if (p >= n) return;
            if (s.startsWith("/>", p)) {
                p += 2;
                return;
            }
            char c = s.charAt(p);
            if (c == '>') {
                p++;
                break;
            }
            if (isNameStart(s.codePointAt(p))) {
                int as = p;
                name();
                add(Kind.XML_ATTR, as);
                skipWs();
                if (at(p) == '=') {
                    p++;
                    skipWs();
                    char q = at(p);
                    if (q == '"' || q == '\'') attrValue(q);
                }
                continue;
            }
            if (c == '<') return; // broken start tag: let the caller go on
            p++;
        }
        content();
    }

    private void attrValue(char q) {
        p++;
        int text = p;
        while (p < n) {
            char c = s.charAt(p);
            if (c == q) {
                if (at(p + 1) == q) {
                    p += 2;
                    continue;
                }
                text(text);
                p++;
                return;
            }
            if ((c == '{' && at(p + 1) == '{') || (c == '}' && at(p + 1) == '}')) {
                p += 2;
                continue;
            }
            if (c == '{') {
                text(text);
                int b = p++;
                add(Kind.PUNCT, b);
                expr(true);
                text = p;
                continue;
            }
            if (c == '<') break; // unterminated value
            p++;
        }
        text(text);
    }

    /** Emits the literal text from start to p, if any. */
    private void text(int start) {
        if (p > start) add(Kind.XML_TEXT, start);
    }

    /** Element content up to and including the end tag. */
    private void content() {
        int text = p;
        while (p < n) {
            char c = s.charAt(p);
            if (c == '<' || (c == '{' && at(p + 1) != '{')) {
                text(text);
            }
            if (c == '<') {
                if (s.startsWith("</", p)) {
                    p += 2;
                    int ns = p;
                    name();
                    if (p > ns) add(Kind.XML_TAG, ns);
                    int e = s.indexOf('>', p);
                    p = e < 0 ? n : e + 1;
                    return;
                }
                if (s.startsWith("<!--", p)) {
                    skipPast("-->");
                } else if (s.startsWith("<![CDATA[", p)) {
                    skipPast("]]>");
                } else if (s.startsWith("<?", p)) {
                    skipPast("?>");
                } else if (p + 1 < n && isNameStart(s.codePointAt(p + 1))) {
                    element();
                } else {
                    p++;
                }
                text = p;
                continue;
            }
            if ((c == '{' && at(p + 1) == '{') || (c == '}' && at(p + 1) == '}')) {
                p += 2;
                continue;
            }
            if (c == '{') {
                int b = p++;
                add(Kind.PUNCT, b);
                expr(true);
                text = p;
                continue;
            }
            p++;
        }
        text(text);
    }

    // ------------------------------------------------------------------ helpers

    private void skipWs() {
        while (p < n && Character.isWhitespace(s.charAt(p))) p++;
    }

    private char at(int i) {
        return i < n ? s.charAt(i) : '\0';
    }

    private void add(Kind k, int start) {
        out.add(new Token(k, start, p, s.substring(start, p)));
    }

    private Token lastSignificant() {
        for (int i = out.size() - 1; i >= 0; i--) {
            Token t = out.get(i);
            if (t.kind != Kind.COMMENT && t.kind != Kind.PRAGMA) return t;
        }
        return null;
    }

    public static boolean isNameStart(int c) {
        return Character.isLetter(c) || c == '_';
    }

    public static boolean isNameChar(int c) {
        if (Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.' || c == 0xB7) return true;
        int t = Character.getType(c);
        return t == Character.NON_SPACING_MARK || t == Character.COMBINING_SPACING_MARK || t == Character.CONNECTOR_PUNCTUATION;
    }
}
