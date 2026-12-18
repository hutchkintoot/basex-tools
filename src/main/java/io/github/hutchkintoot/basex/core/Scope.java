package io.github.hutchkintoot.basex.core;

import io.github.hutchkintoot.basex.core.XqLexer.Kind;
import io.github.hutchkintoot.basex.core.XqLexer.Token;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Local variables (FLWOR clauses, quantifiers, typeswitch cases, function and inline-function
 * parameters, copy/modify) in scope at an offset, found from the tokens.
 *
 * <p>A clause variable is in scope until the bracket that encloses its binding closes; a parameter,
 * for the function body. That is a slight over-approximation (after a FLWOR's return expression,
 * a comma in the same parentheses does not end the scope), which is right for completion and hover.
 */
public final class Scope {
    private Scope() {
    }

    /** A binding: the variable token (with '$') and how it is bound ("for", "let", "param", …). */
    public record Binding(Token var, String how) {
        public String name() {
            return var.text().substring(1);
        }
    }

    /** Keywords directly before a variable that bind it. */
    private static final Set<String> BINDERS = Set.of(
            "for", "let", "at", "count", "some", "every", "case", "default", "previous", "next", "start", "end",
            "copy", "member", "key", "value", "score");

    /** The local variables visible at the offset, innermost last, one per name. */
    public static List<Binding> at(Workspace.Module m, int offset) {
        List<Token> code = m.xq.code;
        int from = regionStart(m, offset);
        Map<String, Binding> out = new LinkedHashMap<>();
        for (int k = 0; k < code.size(); k++) {
            Token t = code.get(k);
            if (t.start() >= offset) break;
            if (t.start() < from || t.kind() != Kind.VAR) continue;
            String how = binding(code, k);
            if (how == null) continue;
            int end = how.equals("param") ? paramScopeEnd(code, k) : clauseScopeEnd(code, k);
            if (end >= 0 && end < offset) continue;
            if (t.end() >= offset) continue; // the variable being typed
            out.remove(t.text());
            out.put(t.text(), new Binding(t, how));
        }
        return new ArrayList<>(out.values());
    }

    /** The local binding a variable token refers to (itself, if it is a binding), or null if it is not local. */
    public static Binding resolve(Workspace.Module m, Token ref) {
        String how = binding(m.xq.code, m.xq.code.indexOf(ref));
        if (how != null) return new Binding(ref, how);
        Binding found = null;
        for (Binding b : at(m, ref.start())) if (b.var().text().equals(ref.text())) found = b;
        return found;
    }

    /** Where the declaration around the offset starts: local variables never cross declarations. */
    private static int regionStart(Workspace.Module m, int offset) {
        for (XqModule.Decl d : m.xq.decls) if (d.start() <= offset && offset < d.end()) return d.start();
        return Math.min(m.xq.bodyStart, offset);
    }

    /** How the variable at index k is bound, or null if it is a reference. */
    static String binding(List<Token> code, int k) {
        if (k < 0) return null;
        Token prev = k > 0 ? code.get(k - 1) : null;
        Token next = k + 1 < code.size() ? code.get(k + 1) : null;
        if (prev == null) return null;
        if (prev.kind() == Kind.NAME && BINDERS.contains(prev.text())) {
            // "order by $x" and "group by $x" refer; "default $x return" binds in a typeswitch
            return prev.text();
        }
        if (prev.is("(") || prev.is(",")) {
            int open = openParen(code, k);
            if (open >= 0 && isParamList(code, open)) return "param";
        }
        // let $a := 1, $b := 2 / for $a in x, $b in y
        if (prev.is(",") && next != null && (next.is(":=") || next.isName("in")) && followsBindingClause(code, k)) return "clause";
        return null;
    }

    /** Whether a ',' before index k continues a for/let/some/every clause rather than a sequence. */
    private static boolean followsBindingClause(List<Token> code, int k) {
        int depth = 0;
        for (int j = k - 1; j >= 0; j--) {
            Token t = code.get(j);
            if (t.is(")") || t.is("]") || t.is("}")) depth++;
            else if (t.is("(") || t.is("[") || t.is("{")) {
                if (depth == 0) return false;
                depth--;
            } else if (depth == 0 && t.kind() == Kind.NAME) {
                if (t.is("for") || t.is("let") || t.is("some") || t.is("every") || t.is("copy")) return true;
                if (t.is("return") || t.is("satisfies") || t.is("where") || t.is("modify")) return false;
            }
        }
        return false;
    }

    /** Index of the '(' whose parentheses contain index k, or -1. */
    private static int openParen(List<Token> code, int k) {
        int depth = 0;
        for (int j = k - 1; j >= 0; j--) {
            Token t = code.get(j);
            if (t.is(")") || t.is("]") || t.is("}")) depth++;
            else if (t.is("(") || t.is("[") || t.is("{")) {
                if (depth == 0) return t.is("(") ? j : -1;
                depth--;
            }
        }
        return -1;
    }

    /** Whether the '(' at index open starts a parameter list: of a declared or an inline function. */
    private static boolean isParamList(List<Token> code, int open) {
        Token before = open > 0 ? code.get(open - 1) : null;
        if (before == null) return false;
        if (before.isName("function") || before.isName("fn")) return true; // inline function
        Token twoBefore = open > 1 ? code.get(open - 2) : null;
        return before.kind() == Kind.NAME && twoBefore != null && twoBefore.isName("function");
    }

    /** End offset of the body of the function whose parameter is at index k, or -1 if open. */
    private static int paramScopeEnd(List<Token> code, int k) {
        int depth = 0;
        int j = k;
        // to the ')' that closes the parameter list
        for (; j < code.size(); j++) {
            Token t = code.get(j);
            if (t.is("(")) depth++;
            else if (t.is(")")) {
                if (depth == 0) break;
                depth--;
            }
        }
        // then the body's braces
        for (; j < code.size() && !code.get(j).is("{") && !code.get(j).is(";"); j++) {
        }
        if (j >= code.size() || !code.get(j).is("{")) return -1;
        return closeOf(code, j);
    }

    /** End offset of the brackets that enclose the binding at index k, or -1 if they stay open. */
    private static int clauseScopeEnd(List<Token> code, int k) {
        int depth = 0;
        for (int j = k + 1; j < code.size(); j++) {
            Token t = code.get(j);
            if (t.is("(") || t.is("[") || t.is("{")) depth++;
            else if (t.is(")") || t.is("]") || t.is("}")) {
                if (depth == 0) return t.start();
                depth--;
            } else if (depth == 0 && t.is(";")) {
                return t.start();
            }
        }
        return -1;
    }

    /** End offset of the bracket matching the opening one at index open, or -1. */
    private static int closeOf(List<Token> code, int open) {
        int depth = 0;
        for (int j = open; j < code.size(); j++) {
            Token t = code.get(j);
            if (t.is("(") || t.is("[") || t.is("{")) depth++;
            else if (t.is(")") || t.is("]") || t.is("}")) {
                depth--;
                if (depth == 0) return t.end();
            }
        }
        return -1;
    }

}
