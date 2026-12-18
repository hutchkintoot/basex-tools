package io.github.hutchkintoot.basex.core;

import io.github.hutchkintoot.basex.core.XqLexer.Kind;
import io.github.hutchkintoot.basex.core.XqLexer.Token;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The structure of one XQuery module, read tolerantly from its tokens: the version declaration,
 * module namespace, prolog declarations and imports. Works on incomplete code: a declaration that
 * is cut off ends at the next one.
 */
public final class XqModule {

    /** A string literal in the source: its value and [start, end) range including the quotes. */
    public record Literal(String value, int start, int end) {}

    public record Annotation(String name, List<String> values, int start, int end) {}

    public record Param(String name, int start, int end, String type, boolean optional) {}

    public enum DeclKind { FUNCTION, VARIABLE, NAMESPACE, OPTION, TYPE, CONTEXT, OTHER }

    /**
     * A prolog declaration. name is the lexical name ("local:f", "$v" without the dollar, a prefix),
     * [nameStart, nameEnd) its range; [start, end) spans the whole declaration including the ';'.
     */
    public record Decl(DeclKind kind, String name, int nameStart, int nameEnd, int start, int end,
                       List<Annotation> annotations, List<Param> params, String type, boolean external, String value) {
        public int minArity() {
            return (int) params.stream().filter(p -> !p.optional()).count();
        }

        public int maxArity() {
            return params.size();
        }

        public Annotation annotation(String name) {
            for (Annotation a : annotations) if (a.name().equals(name)) return a;
            return null;
        }
    }

    /** {@code import module namespace prefix = "uri" at "loc", …;} or {@code import schema …}. */
    public record Import(boolean schema, String prefix, Literal uri, List<Literal> locations, int start, int end) {}

    public final String text;
    public final List<Token> tokens;
    /** Tokens without comments, pragmas and constructor text. */
    public final List<Token> code;
    public String version;
    /** For a library module: its prefix and namespace URI. */
    public String modulePrefix;
    public Literal moduleUri;
    public final List<Import> imports = new ArrayList<>();
    public final List<Decl> decls = new ArrayList<>();
    /** Offset where the query body starts (main modules), or the end of the prolog. */
    public int bodyStart;

    private XqModule(String text) {
        this.text = text;
        this.tokens = XqLexer.tokenize(text);
        this.code = tokens.stream().filter(t -> t.kind() != Kind.COMMENT && t.kind() != Kind.PRAGMA && t.kind() != Kind.XML_TEXT).toList();
    }

    public static XqModule parse(String text) {
        XqModule m = new XqModule(text);
        m.readProlog();
        return m;
    }

    public boolean isLibrary() {
        return moduleUri != null;
    }

    public List<Decl> decls(DeclKind kind) {
        return decls.stream().filter(d -> d.kind() == kind).toList();
    }

    /**
     * The xqDoc comment {@code (:~ … :)} right before an offset (only whitespace between), with the
     * comment markers and leading colons removed; null if there is none.
     */
    public String docComment(int offset) {
        Token found = null;
        for (Token t : tokens) {
            if (t.end() > offset) break;
            found = t;
        }
        if (found == null || found.kind() != Kind.COMMENT || !found.text().startsWith("(:~")) return null;
        if (!text.substring(found.end(), offset).isBlank()) return null;
        String body = found.text().substring(3, found.text().length() - (found.text().endsWith(":)") ? 2 : 0));
        StringBuilder sb = new StringBuilder();
        for (String line : body.split("\\R", -1)) {
            String l = line.strip();
            if (l.startsWith(":")) l = l.substring(1).strip();
            if (!sb.isEmpty() || !l.isEmpty()) sb.append(l).append('\n');
        }
        String s = sb.toString().strip();
        return s.isEmpty() ? null : s;
    }

    /** The token containing the offset or ending exactly at it (the one being typed), or null. */
    public Token tokenAt(int offset) {
        Token best = null;
        for (Token t : tokens) {
            if (t.start() > offset) break;
            if (offset < t.end() || (offset == t.end() && best == null)) best = t;
            if (offset < t.end()) return t;
        }
        return best != null && best.end() == offset ? best : null;
    }

    // ------------------------------------------------------------------ prolog

    private static final Set<String> DECLARE_WHAT = Set.of(
            "namespace", "default", "variable", "function", "option", "boundary-space", "context", "base-uri",
            "ordering", "construction", "copy-namespaces", "decimal-format", "type", "record", "revalidation", "updating");

    private int i;

    private Token tok(int k) {
        return k < code.size() ? code.get(k) : null;
    }

    private Token cur() {
        return tok(i);
    }

    private boolean curIs(String s) {
        Token t = cur();
        return t != null && t.is(s);
    }

    private void readProlog() {
        i = 0;
        if (curIs("xquery") && tok(1) != null && (tok(1).isName("version") || tok(1).isName("encoding"))) {
            int start = cur().start();
            i++;
            if (curIs("version")) {
                i++;
                if (cur() != null && cur().kind() == Kind.STRING) version = cur().value();
            }
            skipToSemicolon(start);
        }
        if (curIs("module") && tok(i + 1) != null && tok(i + 1).isName("namespace")) {
            int start = cur().start();
            i += 2;
            if (cur() != null && cur().kind() == Kind.NAME) modulePrefix = cur().text();
            i++;
            if (curIs("=")) i++;
            if (cur() != null && cur().kind() == Kind.STRING) moduleUri = literal(cur());
            skipToSemicolon(start);
        }
        while (cur() != null) {
            Token t = cur();
            Token next = tok(i + 1);
            if (t.isName("declare") && next != null && (next.is("%") || (next.kind() == Kind.NAME && DECLARE_WHAT.contains(next.text())))) {
                declaration();
            } else if (t.isName("import") && next != null && (next.isName("module") || next.isName("schema"))) {
                importDecl();
            } else {
                break;
            }
        }
        bodyStart = cur() == null ? text.length() : cur().start();
    }

    /** Moves past the ';' that ends the declaration (at bracket depth 0) and returns the end offset. */
    private int skipToSemicolon(int declStart) {
        int depth = 0;
        while (cur() != null) {
            Token t = cur();
            if (t.kind() == Kind.PUNCT) {
                switch (t.text()) {
                    case "(", "[", "{" -> depth++;
                    case ")", "]", "}" -> depth = Math.max(0, depth - 1);
                    case ";" -> {
                        if (depth == 0) {
                            i++;
                            return t.end();
                        }
                    }
                    default -> {
                    }
                }
            } else if (i > 0 && (t.isName("declare") || t.isName("import")) && startsDeclaration(i)) {
                // a missing ';' or '}': the next declaration starts here
                return tok(i - 1).end();
            }
            i++;
        }
        return code.isEmpty() ? declStart : code.get(code.size() - 1).end();
    }

    private boolean startsDeclaration(int k) {
        Token t = tok(k);
        Token next = tok(k + 1);
        if (t == null || next == null) return false;
        Token prev = k > 0 ? tok(k - 1) : null;
        // "declare" as a path step is a name test, not a declaration
        if (prev != null && (prev.is("/") || prev.is("//") || prev.is("::") || prev.is("@"))) return false;
        if (t.isName("declare")) return next.is("%") || (next.kind() == Kind.NAME && DECLARE_WHAT.contains(next.text()));
        return t.isName("import") && (next.isName("module") || next.isName("schema"));
    }

    private void declaration() {
        int start = cur().start();
        i++; // declare
        List<Annotation> anns = annotations();
        Token what = cur();
        if (what == null) return;
        switch (what.text()) {
            case "variable" -> {
                i++;
                variable(start, anns);
            }
            case "function" -> {
                i++;
                function(start, anns);
            }
            case "updating" -> {
                // old syntax: declare updating function
                i++;
                if (curIs("function")) i++;
                function(start, anns);
            }
            case "namespace" -> {
                i++;
                Token name = cur();
                String prefix = name != null && name.kind() == Kind.NAME ? name.text() : null;
                if (prefix != null) i++;
                if (curIs("=")) i++;
                String uri = cur() != null && cur().kind() == Kind.STRING ? cur().value() : null;
                int end = skipToSemicolon(start);
                if (prefix != null) decls.add(new Decl(DeclKind.NAMESPACE, prefix, name.start(), name.end(), start, end, anns, List.of(), null, false, uri));
            }
            case "option" -> {
                i++;
                Token name = cur();
                String value = tok(i + 1) != null && tok(i + 1).kind() == Kind.STRING ? tok(i + 1).value() : null;
                int end = skipToSemicolon(start);
                if (name != null && name.kind() == Kind.NAME) decls.add(new Decl(DeclKind.OPTION, name.text(), name.start(), name.end(), start, end, anns, List.of(), null, false, value));
            }
            case "type", "record" -> {
                i++;
                Token name = cur();
                int end = skipToSemicolon(start);
                if (name != null && name.kind() == Kind.NAME) decls.add(new Decl(DeclKind.TYPE, name.text(), name.start(), name.end(), start, end, anns, List.of(), null, false, null));
            }
            case "context" -> {
                int end = skipToSemicolon(start);
                decls.add(new Decl(DeclKind.CONTEXT, "context", what.start(), what.end(), start, end, anns, List.of(), null, false, null));
            }
            default -> {
                int end = skipToSemicolon(start);
                decls.add(new Decl(DeclKind.OTHER, what.text(), what.start(), what.end(), start, end, anns, List.of(), null, false, null));
            }
        }
    }

    private List<Annotation> annotations() {
        List<Annotation> out = new ArrayList<>();
        while (curIs("%")) {
            int start = cur().start();
            i++;
            Token name = cur();
            if (name == null || name.kind() != Kind.NAME) break;
            i++;
            List<String> values = new ArrayList<>();
            int end = name.end();
            if (curIs("(")) {
                i++;
                while (cur() != null && !curIs(")") && !curIs(";")) {
                    if (cur().kind() == Kind.STRING || cur().kind() == Kind.NUMBER) values.add(cur().value());
                    i++;
                }
                if (curIs(")")) {
                    end = cur().end();
                    i++;
                }
            }
            out.add(new Annotation(name.text(), values, start, end));
        }
        return out;
    }

    private void variable(int start, List<Annotation> anns) {
        Token v = cur();
        if (v == null || v.kind() != Kind.VAR) {
            skipToSemicolon(start);
            return;
        }
        i++;
        String type = null;
        if (curIs("as")) {
            i++;
            type = typeUntil(Set.of(":=", "external", ";"));
        }
        boolean external = curIs("external");
        int end = skipToSemicolon(start);
        decls.add(new Decl(DeclKind.VARIABLE, v.text().substring(1), v.start() + 1, v.end(), start, end, anns, List.of(), type, external, null));
    }

    private void function(int start, List<Annotation> anns) {
        Token name = cur();
        if (name == null || name.kind() != Kind.NAME) {
            skipToSemicolon(start);
            return;
        }
        i++;
        List<Param> params = new ArrayList<>();
        if (curIs("(")) {
            i++;
            while (cur() != null && !curIs(")")) {
                Token p = cur();
                if (p.kind() == Kind.VAR) {
                    i++;
                    String type = null;
                    boolean optional = false;
                    if (curIs("as")) {
                        i++;
                        type = typeUntil(Set.of(",", ")", ":=", "{"));
                    }
                    if (curIs(":=")) {
                        optional = true;
                        skipParamDefault();
                    }
                    params.add(new Param(p.text().substring(1), p.start(), p.end(), type, optional));
                    if (curIs(",")) i++;
                } else if (p.is("{") || p.is(";") || p.isName("declare")) {
                    break; // broken parameter list
                } else {
                    i++;
                }
            }
            if (curIs(")")) i++;
        }
        String type = null;
        if (curIs("as")) {
            i++;
            type = typeUntil(Set.of("{", "external", ";"));
        }
        boolean external = curIs("external");
        int end = skipToSemicolon(start);
        decls.add(new Decl(DeclKind.FUNCTION, name.text(), name.start(), name.end(), start, end, anns, params, type, external, null));
    }

    private void skipParamDefault() {
        int depth = 0;
        i++; // :=
        while (cur() != null) {
            Token t = cur();
            if (t.is("(") || t.is("[") || t.is("{")) depth++;
            else if (t.is(")") || t.is("]") || t.is("}")) {
                if (depth == 0) return;
                depth--;
            } else if (t.is(",") && depth == 0) return;
            i++;
        }
    }

    /** The source text of a sequence type, up to one of the stop tokens at bracket depth 0. */
    private String typeUntil(Set<String> stops) {
        int from = cur() == null ? text.length() : cur().start();
        int to = from;
        int depth = 0;
        while (cur() != null) {
            Token t = cur();
            if (depth == 0 && (stops.contains(t.text()) && (t.kind() == Kind.PUNCT || t.kind() == Kind.NAME))) break;
            if (depth == 0 && t.isName("declare")) break;
            if (t.is("(") || t.is("[")) depth++;
            else if (t.is(")") || t.is("]")) {
                if (depth == 0) break;
                depth--;
            }
            to = t.end();
            i++;
        }
        return to > from ? text.substring(from, to).replaceAll("\\s+", " ").trim() : null;
    }

    private void importDecl() {
        int start = cur().start();
        i++; // import
        boolean schema = curIs("schema");
        i++;
        String prefix = null;
        if (curIs("namespace")) {
            i++;
            if (cur() != null && cur().kind() == Kind.NAME) {
                prefix = cur().text();
                i++;
            }
            if (curIs("=")) i++;
        } else if (schema && curIs("default")) {
            i += 3; // default element namespace
        }
        Literal uri = null;
        if (cur() != null && cur().kind() == Kind.STRING) {
            uri = literal(cur());
            i++;
        }
        List<Literal> locs = new ArrayList<>();
        if (curIs("at")) {
            i++;
            while (cur() != null && cur().kind() == Kind.STRING) {
                locs.add(literal(cur()));
                i++;
                if (curIs(",")) i++;
                else break;
            }
        }
        int end = skipToSemicolon(start);
        imports.add(new Import(schema, prefix, uri, locs, start, end));
    }

    private static Literal literal(Token t) {
        return new Literal(t.value(), t.start(), t.end());
    }
}
