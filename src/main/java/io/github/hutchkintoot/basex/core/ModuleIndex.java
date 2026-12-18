package io.github.hutchkintoot.basex.core;

import io.github.hutchkintoot.basex.core.Workspace.Module;
import io.github.hutchkintoot.basex.core.XqModule.Decl;
import io.github.hutchkintoot.basex.core.XqModule.DeclKind;
import io.github.hutchkintoot.basex.core.XqModule.Import;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which user-defined functions and variables a module can see, and where they are declared.
 *
 * <p>Names are compared by namespace URI, never by prefix: a library may declare
 * {@code module namespace u = "urn:util"} while its importer writes {@code import module namespace x = "urn:util"},
 * and {@code x:f} then means {@code u:f}. Imports are resolved the way BaseX resolves them: through
 * their {@code at} locations, or without locations through the BaseX repository. Imports are not
 * transitive, as in XQuery. Everything works on unsaved buffers and on modules with syntax errors.
 */
public final class ModuleIndex {

    /** Finds the files of a module URI in the BaseX repository. */
    public interface Repo {
        List<URI> files(String moduleUri);
    }

    public static final String FN_URI = "http://www.w3.org/2005/xpath-functions";
    private static final String XQ_URI = "http://www.w3.org/2012/xquery";

    /** A user-defined function or global variable, with its expanded name. */
    public record Def(DeclKind kind, QName name, Module module, Decl decl) {
        public boolean isPrivate() {
            return decl.annotations().stream().anyMatch(a -> a.name().equals("private")
                    || a.name().equals("Q{" + XQ_URI + "}private"));
        }

        public boolean acceptsArity(int arity) {
            return arity < 0 || (arity >= decl.minArity() && arity <= decl.maxArity());
        }

        /** The same declaration, possibly from another parse of the same file. */
        public boolean sameAs(Def o) {
            return o != null && kind == o.kind && module.uri.equals(o.module.uri) && decl.nameStart() == o.decl.nameStart();
        }

        /** The xqDoc comment before the declaration, or null. */
        public String doc() {
            return module.xq.docComment(decl.start());
        }
    }

    /** An import and the modules it brings in (empty when it cannot be resolved). */
    public record Resolved(Import imp, List<Module> modules) {}

    private final Workspace ws;
    private final Map<String, String> predeclared;
    private final Repo repo;

    public ModuleIndex(Workspace ws, Map<String, String> predeclared, Repo repo) {
        this.ws = ws;
        this.predeclared = Map.copyOf(predeclared);
        this.repo = repo;
    }

    public ModuleIndex(Workspace ws, BaseXEnv env) {
        this(ws, env.predeclaredNamespaces(), env);
    }

    public Map<String, String> predeclared() {
        return predeclared;
    }

    // ------------------------------------------------------------------ names

    /** Per module text (a Module is immutable): its prefixes and declarations. */
    private final Map<Module, Map<String, String>> prefixCache = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private final Map<Module, List<Def>> declaredCache = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** Prefix → namespace URI in a module: predeclared, then the module's own, declared and imported prefixes. */
    public Map<String, String> prefixes(Module m) {
        Map<String, String> cached = prefixCache.get(m);
        if (cached != null) return cached;
        Map<String, String> out = computePrefixes(m);
        prefixCache.put(m, out);
        return out;
    }

    private Map<String, String> computePrefixes(Module m) {
        Map<String, String> out = new LinkedHashMap<>(predeclared);
        XqModule xq = m.xq;
        if (xq.modulePrefix != null && xq.moduleUri != null) out.put(xq.modulePrefix, xq.moduleUri.value());
        for (Import imp : xq.imports) {
            if (imp.prefix() != null && imp.uri() != null) out.put(imp.prefix(), imp.uri().value());
        }
        for (Decl d : xq.decls(DeclKind.NAMESPACE)) {
            if (d.value() != null) out.put(d.name(), d.value());
        }
        return java.util.Collections.unmodifiableMap(out);
    }

    /** The namespace of unprefixed function names: fn, unless the module declares another. */
    public String defaultFunctionNamespace(Module m) {
        String uri = defaultNamespace(m, "function");
        return uri != null ? uri : FN_URI;
    }

    private static String defaultNamespace(Module m, String which) {
        List<XqLexer.Token> code = m.xq.code;
        for (Decl d : m.xq.decls(DeclKind.OTHER)) {
            if (!d.name().equals("default")) continue;
            // declare default (function|element) namespace "uri";
            for (int k = 0; k < code.size(); k++) {
                XqLexer.Token t = code.get(k);
                if (t.start() < d.start() || t.start() >= d.end()) continue;
                if (t.isName(which) && k + 2 < code.size() && code.get(k + 1).isName("namespace") && code.get(k + 2).kind() == XqLexer.Kind.STRING) {
                    return code.get(k + 2).value();
                }
            }
        }
        return null;
    }

    /** The expanded name of a function name as written in the module, or null if its prefix is unknown. */
    public QName functionName(Module m, String lexical) {
        return expand(m, lexical, defaultFunctionNamespace(m));
    }

    /** The expanded name of a variable name as written (with or without '$'); unprefixed names have no namespace. */
    public QName variableName(Module m, String lexical) {
        return expand(m, lexical.startsWith("$") ? lexical.substring(1) : lexical, "");
    }

    private QName expand(Module m, String lexical, String defaultUri) {
        QName eq = QName.parseEQName(lexical);
        if (eq != null) return eq;
        int colon = lexical.indexOf(':');
        if (colon < 0) return new QName(defaultUri, lexical);
        String uri = prefixes(m).get(lexical.substring(0, colon));
        return uri == null ? null : new QName(uri, lexical.substring(colon + 1));
    }

    // ------------------------------------------------------------------ imports

    /** The modules an import brings in: its at locations, or else the BaseX repository's modules for its URI. */
    public List<Module> resolve(Module m, Import imp) {
        List<Module> out = new ArrayList<>();
        if (imp.schema() || imp.uri() == null) return out;
        String uri = imp.uri().value();
        Set<URI> files = new LinkedHashSet<>();
        if (!imp.locations().isEmpty()) {
            for (Workspace.Link l : m.links) if (l.imp() == imp) files.add(l.target());
        } else {
            files.addAll(repo.files(uri));
        }
        for (URI f : files) {
            Module lib = ws.module(f);
            // a file that declares another namespace is not part of this import (BaseX reports that)
            if (lib != null && lib.xq.isLibrary() && uri.equals(lib.xq.moduleUri.value())) out.add(lib);
        }
        return out;
    }

    public List<Resolved> imports(Module m) {
        List<Resolved> out = new ArrayList<>();
        for (Import imp : m.xq.imports) if (!imp.schema()) out.add(new Resolved(imp, resolve(m, imp)));
        return out;
    }

    // ------------------------------------------------------------------ declarations

    /** The functions and global variables declared in a module, with expanded names. */
    public List<Def> declared(Module m) {
        List<Def> cached = declaredCache.get(m);
        if (cached != null) return cached;
        List<Def> out = new ArrayList<>();
        for (Decl d : m.xq.decls) {
            QName name = switch (d.kind()) {
                case FUNCTION -> functionName(m, d.name());
                case VARIABLE -> variableName(m, d.name());
                default -> null;
            };
            if (name != null) out.add(new Def(d.kind(), name, m, d));
        }
        out = List.copyOf(out);
        declaredCache.put(m, out);
        return out;
    }

    /** What a module can use: all of its own declarations, and the public ones of the modules it imports. */
    public List<Def> visible(Module m) {
        List<Def> out = new ArrayList<>(declared(m));
        Set<URI> seen = new LinkedHashSet<>();
        seen.add(m.uri);
        for (Resolved r : imports(m)) {
            for (Module lib : r.modules()) {
                if (!seen.add(lib.uri)) continue;
                for (Def d : declared(lib)) {
                    // only the imported namespace is visible, and nothing private
                    if (!d.isPrivate() && d.name().uri().equals(r.imp().uri().value())) out.add(d);
                }
            }
        }
        return out;
    }

    /** Visible functions with this name that accept the arity (any arity if negative). */
    public List<Def> functions(Module m, QName name, int arity) {
        List<Def> out = new ArrayList<>();
        for (Def d : visible(m)) if (d.kind() == DeclKind.FUNCTION && d.name().equals(name) && d.acceptsArity(arity)) out.add(d);
        return out;
    }

    /** The visible global variable with this name, or null. */
    public Def variable(Module m, QName name) {
        for (Def d : visible(m)) if (d.kind() == DeclKind.VARIABLE && d.name().equals(name)) return d;
        return null;
    }

    // ------------------------------------------------------------------ workspace-wide

    /** Library modules in the workspace, by module namespace URI (one URI can have several files). */
    public Map<String, List<Module>> workspaceLibraries() {
        Map<String, List<Module>> out = new LinkedHashMap<>();
        for (URI f : ws.files()) {
            Module lib = ws.module(f);
            if (lib != null && lib.xq.isLibrary()) out.computeIfAbsent(lib.xq.moduleUri.value(), k -> new ArrayList<>()).add(lib);
        }
        return out;
    }

    /** Every module, in the workspace or in the BaseX repository, that declares this namespace URI. */
    public List<Module> libraries(String moduleUri) {
        List<Module> out = new ArrayList<>(workspaceLibraries().getOrDefault(moduleUri, List.of()));
        Set<URI> seen = new LinkedHashSet<>();
        for (Module x : out) seen.add(x.uri);
        for (URI f : repo.files(moduleUri)) {
            if (!seen.add(f)) continue;
            Module lib = ws.module(f);
            if (lib != null && lib.xq.isLibrary() && moduleUri.equals(lib.xq.moduleUri.value())) out.add(lib);
        }
        return out;
    }
}
