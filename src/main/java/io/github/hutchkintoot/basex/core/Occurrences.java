package io.github.hutchkintoot.basex.core;

import io.github.hutchkintoot.basex.core.ModuleIndex.Def;
import io.github.hutchkintoot.basex.core.Resolver.Target;
import io.github.hutchkintoot.basex.core.Resolver.What;
import io.github.hutchkintoot.basex.core.Workspace.Module;
import io.github.hutchkintoot.basex.core.XqLexer.Kind;
import io.github.hutchkintoot.basex.core.XqLexer.Token;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Where a variable or function occurs: the declaration and every reference, across the workspace
 * for globals and functions. The basis of references, highlighting and rename.
 */
public final class Occurrences {

    /**
     * One occurrence. [nameStart, end) is its local name (what a rename replaces): after the '$',
     * the prefix and colon, or the {@code Q{uri}}.
     */
    public record Occurrence(Module module, Token token, int nameStart, int end, boolean isDecl) {}

    private final Workspace ws;
    private final Resolver resolver;

    public Occurrences(Workspace ws, Resolver resolver) {
        this.ws = ws;
        this.resolver = resolver;
    }

    /** All occurrences of what the target refers to, in file order; empty for imports. */
    public List<Occurrence> of(Module m, Target t) {
        if (t.what() == What.VARIABLE && t.local() != null) return local(m, t.local());
        if (t.what() == What.VARIABLE) return t.defs().isEmpty() ? List.of() : global(t.defs().get(0));
        if (t.what() == What.FUNCTION && !t.defs().isEmpty()) return functions(t.defs());
        if (t.what() == What.FUNCTION && !t.builtins().isEmpty() && t.name() != null) return builtinCalls(t.name());
        return List.of();
    }

    // ------------------------------------------------------------------ variables

    private List<Occurrence> local(Module m, Scope.Binding b) {
        List<Occurrence> out = new ArrayList<>();
        VarLinks links = resolver.links(m);
        if (links != null) {
            for (int off : links.referencesOf(b.var().start())) {
                Token t = tokenAt(m, off);
                if (t != null) out.add(occurrence(m, t, off == b.var().start()));
            }
            return out;
        }
        for (Token t : m.xq.code) {
            if (t.kind() != Kind.VAR || !t.text().equals(b.var().text())) continue;
            Scope.Binding r = Scope.resolve(m, t);
            if (r != null && r.var().start() == b.var().start()) out.add(occurrence(m, t, t.start() == b.var().start()));
        }
        return out;
    }

    private List<Occurrence> global(Def d) {
        List<Occurrence> out = new ArrayList<>();
        ModuleIndex index = resolver.index();
        for (Module m : candidates(d)) {
            for (Token t : m.xq.code) {
                if (t.kind() != Kind.VAR || !t.text().endsWith(d.name().local())) continue;
                if (!d.name().equals(index.variableName(m, t.text()))) continue;
                if (resolver.local(m, t) != null) continue; // a local variable of the same name
                boolean isDecl = m.uri.equals(d.module().uri) && t.start() == d.decl().nameStart() - 1;
                out.add(occurrence(m, t, isDecl));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ functions

    private List<Occurrence> functions(List<Def> defs) {
        Map<String, Occurrence> out = new LinkedHashMap<>();
        for (Def d : defs) {
            for (Module m : candidates(d)) {
                for (Token t : m.xq.code) {
                    if (t.kind() != Kind.NAME || !t.text().endsWith(d.name().local())) continue;
                    Target r = resolver.at(m, t.start());
                    if (r == null || r.what() != What.FUNCTION || r.defs().stream().noneMatch(d::sameAs)) continue;
                    boolean isDecl = m.uri.equals(d.module().uri) && t.start() == d.decl().nameStart();
                    out.putIfAbsent(m.uri + "#" + t.start(), occurrence(m, t, isDecl));
                }
            }
        }
        return new ArrayList<>(out.values());
    }

    /** Calls of a built-in function in the workspace (any arity). */
    private List<Occurrence> builtinCalls(QName name) {
        List<Occurrence> out = new ArrayList<>();
        for (URI f : ws.files()) {
            Module m = ws.module(f);
            if (m == null) continue;
            for (Token t : m.xq.code) {
                if (t.kind() != Kind.NAME || !t.text().endsWith(name.local())) continue;
                Target r = resolver.at(m, t.start());
                if (r != null && r.what() == What.FUNCTION && name.equals(r.name()) && r.defs().isEmpty()) out.add(occurrence(m, t, false));
            }
        }
        return out;
    }

    /** The declaring module and the workspace modules that can see the declaration. */
    private List<Module> candidates(Def d) {
        List<Module> out = new ArrayList<>();
        out.add(d.module());
        ModuleIndex index = resolver.index();
        for (URI f : ws.files()) {
            if (f.equals(d.module().uri)) continue;
            Module m = ws.module(f);
            if (m == null) continue;
            if (index.visible(m).stream().anyMatch(d::sameAs)) out.add(m);
        }
        return out;
    }

    // ------------------------------------------------------------------ helpers

    private static Token tokenAt(Module m, int start) {
        for (Token t : m.xq.code) {
            if (t.start() == start) return t;
            if (t.start() > start) break;
        }
        return null;
    }

    private static Occurrence occurrence(Module m, Token t, boolean isDecl) {
        return new Occurrence(m, t, localNameStart(t), t.end(), isDecl);
    }

    /** Where the local part of a name token starts: after '$', a prefix and ':', or {@code Q{…}}. */
    public static int localNameStart(Token t) {
        String s = t.text();
        int i = s.startsWith("$") ? 1 : 0;
        int brace = s.lastIndexOf('}');
        if (brace >= 0) return t.start() + brace + 1;
        int colon = s.lastIndexOf(':');
        if (colon >= 0) return t.start() + colon + 1;
        return t.start() + i;
    }

    private static final Pattern NCNAME = Pattern.compile("[\\p{L}_][\\p{L}\\p{N}_.\\-\\p{Mn}\\p{Mc}·]*");

    /** The local name a rename should write, from what the user typed ($ and a prefix are dropped), or null if invalid. */
    public static String newLocalName(String typed) {
        String s = typed.strip();
        if (s.startsWith("$")) s = s.substring(1);
        int brace = s.lastIndexOf('}');
        if (brace >= 0) s = s.substring(brace + 1);
        int colon = s.lastIndexOf(':');
        if (colon >= 0) s = s.substring(colon + 1);
        return NCNAME.matcher(s).matches() ? s : null;
    }
}
