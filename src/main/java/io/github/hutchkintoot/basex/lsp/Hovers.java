package io.github.hutchkintoot.basex.lsp;

import io.github.hutchkintoot.basex.core.Builtins;
import io.github.hutchkintoot.basex.core.ModuleIndex.Def;
import io.github.hutchkintoot.basex.core.Resolver.Target;
import io.github.hutchkintoot.basex.core.Workspace.Module;
import io.github.hutchkintoot.basex.core.XqModule;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/** Hover text, as Markdown, for what {@link io.github.hutchkintoot.basex.core.Resolver} found. */
final class Hovers {
    private Hovers() {
    }

    static String markdown(Module m, Target t) {
        return switch (t.what()) {
            case FUNCTION -> function(m, t);
            case VARIABLE -> variable(m, t);
            case IMPORT_URI -> importUri(m, t);
            case IMPORT_LOCATION -> importLocation(t);
        };
    }

    private static String function(Module m, Target t) {
        List<String> parts = new ArrayList<>();
        for (Builtins.Fn f : t.builtins()) {
            parts.add(code(f.signature()) + (f.docUrl() == null ? "" : "\n[Documentation](" + f.docUrl() + ")"));
        }
        for (Def d : t.defs()) {
            String label = t.token().text();
            parts.add(code("declare " + annotations(d) + "function " + Completer.signature(label, d)) + "\n" + about(m, d));
        }
        if (parts.isEmpty()) {
            if (t.name() == null) return "*Unknown namespace prefix in* `" + t.token().text() + "`";
            return null;
        }
        return String.join("\n\n---\n\n", parts);
    }

    private static String variable(Module m, Target t) {
        if (t.local() != null) {
            int line = m.lines.line(t.local().var().start()) + 1;
            String how = t.local().how();
            String what = switch (how) {
                case "param" -> "parameter";
                case "clause" -> "clause variable";
                default -> "`" + how + "` variable";
            };
            return code(t.local().var().text()) + "\nLocal " + what + ", bound on line " + line;
        }
        for (Def d : t.defs()) {
            XqModule.Decl decl = d.decl();
            String sig = "declare " + annotations(d) + "variable $" + t.token().text().substring(1)
                    + (decl.type() == null ? "" : " as " + decl.type()) + (decl.external() ? " external" : "");
            return code(sig) + "\n" + about(m, d);
        }
        return null;
    }

    private static String importUri(Module m, Target t) {
        if (t.files().isEmpty()) {
            return t.imp().locations().isEmpty()
                    ? "*Not found in the BaseX repository.*"
                    : "*No module with this namespace at the given locations.*";
        }
        StringBuilder sb = new StringBuilder("Module files:\n");
        for (URI f : t.files()) sb.append("\n- `").append(LspUtil.displayPath(m.uri, f)).append('`');
        return sb.toString();
    }

    private static String importLocation(Target t) {
        if (t.files().isEmpty()) return null;
        return "`" + t.files().get(0).getPath() + "`";
    }

    private static String annotations(Def d) {
        StringBuilder sb = new StringBuilder();
        for (XqModule.Annotation a : d.decl().annotations()) {
            sb.append('%').append(a.name());
            if (!a.values().isEmpty()) sb.append("(\"").append(String.join("\", \"", a.values())).append("\")");
            sb.append(' ');
        }
        return sb.toString();
    }

    /** The xqDoc comment and where the declaration is, if not in this module. */
    private static String about(Module m, Def d) {
        StringBuilder sb = new StringBuilder();
        if (d.doc() != null) sb.append(LspUtil.xqdoc(d.doc())).append("\n\n");
        if (!d.module().uri.equals(m.uri)) sb.append("*").append(LspUtil.displayPath(m.uri, d.module().uri)).append("*");
        return sb.toString().strip();
    }

    private static String code(String s) {
        return "```xquery\n" + s + "\n```";
    }
}
