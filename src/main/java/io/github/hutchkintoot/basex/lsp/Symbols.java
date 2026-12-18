package io.github.hutchkintoot.basex.lsp;

import io.github.hutchkintoot.basex.core.Workspace.Module;
import io.github.hutchkintoot.basex.core.XqModule;
import io.github.hutchkintoot.basex.core.XqModule.Annotation;
import io.github.hutchkintoot.basex.core.XqModule.Decl;
import io.github.hutchkintoot.basex.core.XqModule.Param;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.SymbolKind;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** The outline of a module: imports, namespaces, options, types, variables and functions (with RESTXQ endpoints). */
final class Symbols {
    private Symbols() {
    }

    private static final List<String> HTTP_METHODS = List.of("GET", "POST", "PUT", "DELETE", "HEAD", "OPTIONS", "PATCH");

    static List<DocumentSymbol> documentSymbols(Module m) {
        XqModule xq = m.xq;
        List<DocumentSymbol> out = new ArrayList<>();
        if (xq.isLibrary()) {
            XqModule.Literal u = xq.moduleUri;
            out.add(symbol(m, "module " + (xq.modulePrefix == null ? "" : xq.modulePrefix), SymbolKind.Module, u.value(), u.start(), u.end(), u.start(), u.end()));
        }
        for (XqModule.Import imp : xq.imports) {
            String name = (imp.schema() ? "import schema " : "import ") + (imp.prefix() == null ? "" : imp.prefix() + " = ")
                    + (imp.uri() == null ? "" : imp.uri().value());
            String detail = imp.locations().isEmpty() ? null : String.join(", ", imp.locations().stream().map(XqModule.Literal::value).toList());
            int ss = imp.uri() != null ? imp.uri().start() : imp.start();
            int se = imp.uri() != null ? imp.uri().end() : imp.start();
            out.add(symbol(m, name, SymbolKind.Package, detail, imp.start(), imp.end(), ss, se));
        }
        for (Decl d : xq.decls) {
            DocumentSymbol s = switch (d.kind()) {
                case NAMESPACE -> symbol(m, "namespace " + d.name(), SymbolKind.Namespace, d.value(), d.start(), d.end(), d.nameStart(), d.nameEnd());
                case OPTION -> symbol(m, "option " + d.name(), SymbolKind.Property, d.value(), d.start(), d.end(), d.nameStart(), d.nameEnd());
                case TYPE -> symbol(m, d.name(), SymbolKind.Struct, null, d.start(), d.end(), d.nameStart(), d.nameEnd());
                case VARIABLE -> symbol(m, "$" + d.name(), SymbolKind.Variable,
                        join(d.type() == null ? null : "as " + d.type(), d.external() ? "external" : null), d.start(), d.end(), d.nameStart() - 1, d.nameEnd());
                case FUNCTION -> function(m, d);
                default -> null;
            };
            if (s != null) out.add(s);
        }
        return out;
    }

    private static DocumentSymbol function(Module m, Decl d) {
        String arity = d.minArity() == d.maxArity() ? String.valueOf(d.maxArity()) : d.minArity() + "-" + d.maxArity();
        String rest = restxq(d);
        StringBuilder sig = new StringBuilder("(");
        for (Param p : d.params()) {
            if (sig.length() > 1) sig.append(", ");
            sig.append('$').append(p.name());
            if (p.type() != null) sig.append(" as ").append(p.type());
            if (p.optional()) sig.append(" := …");
        }
        sig.append(')');
        if (d.type() != null) sig.append(" as ").append(d.type());
        if (d.external()) sig.append(" external");
        DocumentSymbol s = symbol(m, d.name() + "#" + arity, rest != null ? SymbolKind.Event : SymbolKind.Function,
                join(rest, sig.toString()), d.start(), d.end(), d.nameStart(), d.nameEnd());
        List<DocumentSymbol> kids = new ArrayList<>();
        for (Param p : d.params()) kids.add(symbol(m, "$" + p.name(), SymbolKind.Variable, p.type(), p.start(), p.end(), p.start(), p.end()));
        s.setChildren(kids);
        return s;
    }

    /** "GET POST /path" for a RESTXQ function, else null. */
    static String restxq(Decl d) {
        String path = null;
        List<String> methods = new ArrayList<>();
        for (Annotation a : d.annotations()) {
            String n = a.name();
            int colon = n.indexOf(':');
            String prefix = colon < 0 ? "" : n.substring(0, colon);
            String local = colon < 0 ? n : n.substring(colon + 1);
            if (!prefix.equals("rest") && !n.startsWith("Q{http://exquery.org/ns/restxq}")) continue;
            if (n.startsWith("Q{")) local = n.substring(n.indexOf('}') + 1);
            if (local.equals("path") && !a.values().isEmpty()) path = a.values().get(0);
            else if (HTTP_METHODS.contains(local.toUpperCase(Locale.ROOT)) && local.equals(local.toUpperCase(Locale.ROOT))) methods.add(local);
            else if (local.equals("method") && !a.values().isEmpty()) methods.add(a.values().get(0));
            else if (local.equals("error")) path = path == null ? "error " + String.join(" ", a.values()) : path;
        }
        if (path == null) return null;
        return (methods.isEmpty() ? "" : String.join(" ", methods) + " ") + path;
    }

    private static String join(String a, String b) {
        if (a == null) return b;
        if (b == null) return a;
        return a + " " + b;
    }

    private static DocumentSymbol symbol(Module m, String name, SymbolKind kind, String detail, int start, int end, int selStart, int selEnd) {
        selStart = Math.max(start, selStart);
        selEnd = Math.min(Math.max(selStart, selEnd), Math.max(end, selStart));
        if (end < selEnd) end = selEnd;
        return new DocumentSymbol(name.isBlank() ? "?" : name, kind, LspUtil.range(m, start, end), LspUtil.range(m, selStart, selEnd), detail);
    }
}
