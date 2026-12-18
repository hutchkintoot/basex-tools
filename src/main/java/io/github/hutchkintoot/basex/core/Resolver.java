package io.github.hutchkintoot.basex.core;

import io.github.hutchkintoot.basex.core.ModuleIndex.Def;
import io.github.hutchkintoot.basex.core.Workspace.Module;
import io.github.hutchkintoot.basex.core.XqLexer.Kind;
import io.github.hutchkintoot.basex.core.XqLexer.Token;
import io.github.hutchkintoot.basex.core.XqModule.DeclKind;
import io.github.hutchkintoot.basex.core.XqModule.Import;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/** What the name, variable or import at an offset is, and what it refers to. */
public final class Resolver {

    public enum What { FUNCTION, VARIABLE, IMPORT_URI, IMPORT_LOCATION }

    /**
     * The thing at an offset.
     *
     * @param token     the token under the cursor
     * @param name      for functions and variables: the expanded name (null if the prefix is unknown)
     * @param arity     for functions: the number of arguments, or -1 if unknown (a declaration, a bare name)
     * @param defs      user-defined declarations it refers to
     * @param builtins  built-in functions it refers to
     * @param local     for a local variable: its binding
     * @param imp       for an import's URI or location: the import
     * @param files     for an import: the files it refers to
     */
    public record Target(What what, Token token, QName name, int arity, List<Def> defs, List<Builtins.Fn> builtins,
                         Scope.Binding local, Import imp, List<URI> files) {}

    private final ModuleIndex index;
    private final Builtins builtins;
    private final java.util.function.Function<Module, VarLinks> links;

    /** A resolver that finds local variables from the tokens only. */
    public Resolver(ModuleIndex index, Builtins builtins) {
        this(index, builtins, m -> null);
    }

    /** A resolver that asks BaseX's parser for local variables (links), falling back to the tokens. */
    public Resolver(ModuleIndex index, Builtins builtins, java.util.function.Function<Module, VarLinks> links) {
        this.index = index;
        this.builtins = builtins;
        this.links = links;
    }

    public ModuleIndex index() {
        return index;
    }

    /** BaseX's variable links for the module, or null if it does not parse. */
    public VarLinks links(Module m) {
        return links.apply(m);
    }

    /** The local binding a variable token refers to, or null for a global (or unknown) variable. */
    public Scope.Binding local(Module m, Token var) {
        VarLinks l = links.apply(m);
        if (l == null) return Scope.resolve(m, var);
        Integer b = l.bindingOf(var);
        if (b == null) return null;
        List<Token> code = m.xq.code;
        for (int k = 0; k < code.size(); k++) {
            if (code.get(k).start() == b) {
                String how = Scope.binding(code, k);
                return new Scope.Binding(code.get(k), how == null ? "local" : how);
            }
        }
        return null;
    }

    /** The target at the offset (inside a token or at its end), or null. */
    public Target at(Module m, int offset) {
        List<Token> code = m.xq.code;
        int k = indexAt(code, offset);
        if (k < 0) return null;
        Token t = code.get(k);
        if (t.kind() == Kind.STRING) return importString(m, t);
        if (t.kind() == Kind.VAR) return variable(m, t);
        if (t.kind() == Kind.NAME) return function(m, code, k);
        return null;
    }

    /** The token containing the offset; a name ending at the offset wins over a '(' starting there. */
    private static int indexAt(List<Token> code, int offset) {
        for (int k = 0; k < code.size(); k++) {
            Token t = code.get(k);
            if (t.start() > offset) break;
            Kind kd = t.kind();
            if (offset == t.end() && (kd == Kind.NAME || kd == Kind.VAR || kd == Kind.STRING)) return k;
            if (offset < t.end()) return k;
        }
        return -1;
    }

    private Target variable(Module m, Token t) {
        Scope.Binding local = local(m, t);
        QName name = index.variableName(m, t.text());
        if (local != null) return new Target(What.VARIABLE, t, name, -1, List.of(), List.of(), local, null, List.of());
        List<Def> defs = new ArrayList<>();
        if (name != null) {
            Def d = index.variable(m, name);
            if (d != null) defs.add(d);
        }
        return new Target(What.VARIABLE, t, name, -1, defs, List.of(), null, null, List.of());
    }

    private Target function(Module m, List<Token> code, int k) {
        Token t = code.get(k);
        Token prev = k > 0 ? code.get(k - 1) : null;
        Token next = k + 1 < code.size() ? code.get(k + 1) : null;
        if (prev != null && prev.is("%")) return null; // an annotation
        boolean declared = prev != null && prev.isName("function") && isDeclaration(m, t);
        int arity;
        if (next != null && next.is("#") && k + 2 < code.size() && code.get(k + 2).kind() == Kind.NUMBER) {
            arity = parseInt(code.get(k + 2).text());
        } else if (next != null && next.is("(")) {
            if (declared) arity = -1;
            else if (prev != null && (prev.isName("function") || prev.is("::") || prev.is("@"))) return null;
            else arity = arguments(code, k + 1);
        } else {
            return null; // a name test, keyword or type, not a function
        }
        if (isKeyword(t.text()) && !declared) return null; // if (…), typeswitch (…), …
        QName name = index.functionName(m, t.text());
        if (name == null) return new Target(What.FUNCTION, t, null, arity, List.of(), List.of(), null, null, List.of());
        List<Def> defs = index.functions(m, name, arity);
        if (declared) {
            defs = new ArrayList<>(defs);
            defs.removeIf(d -> d.module() != m || d.decl().nameStart() != t.start());
            for (Def d : index.declared(m)) if (d.decl().nameStart() == t.start() && !defs.contains(d)) defs.add(d);
        }
        List<Builtins.Fn> bs = declared ? List.of() : builtins.lookup(name, arity);
        return new Target(What.FUNCTION, t, name, arity, defs, bs, null, null, List.of());
    }

    private static boolean isDeclaration(Module m, Token t) {
        for (XqModule.Decl d : m.xq.decls(DeclKind.FUNCTION)) if (d.nameStart() == t.start()) return true;
        return false;
    }

    /** Keywords that look like function calls: {@code if (}, {@code switch (}, … */
    private static boolean isKeyword(String s) {
        return switch (s) {
            case "if", "switch", "typeswitch", "item", "node", "element", "attribute", "document-node", "text", "comment",
                 "processing-instruction", "namespace-node", "schema-element", "schema-attribute", "empty-sequence",
                 "function", "fn", "map", "array", "record", "enum", "union", "gnode", "jnode" -> true;
            default -> false;
        };
    }

    /** The number of arguments of the call whose '(' is at index open. */
    static int arguments(List<Token> code, int open) {
        int depth = 0;
        int commas = 0;
        boolean any = false;
        for (int j = open; j < code.size(); j++) {
            Token t = code.get(j);
            if (t.is("(") || t.is("[") || t.is("{")) {
                depth++;
                if (depth > 1) any = true;
                continue;
            }
            if (t.is(")") || t.is("]") || t.is("}")) {
                depth--;
                if (depth == 0) return any ? commas + 1 : 0;
                continue;
            }
            if (depth == 1) {
                if (t.is(",")) commas++;
                else any = true;
            }
        }
        return any ? commas + 1 : -1; // unclosed: count what is there
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private Target importString(Module m, Token t) {
        for (Import imp : m.xq.imports) {
            if (imp.schema()) continue;
            if (imp.uri() != null && imp.uri().start() == t.start()) {
                List<URI> files = new ArrayList<>();
                for (Module lib : index.resolve(m, imp)) files.add(lib.uri);
                return new Target(What.IMPORT_URI, t, null, -1, List.of(), List.of(), null, imp, files);
            }
            for (XqModule.Literal loc : imp.locations()) {
                if (loc.start() != t.start()) continue;
                URI target = Workspace.resolve(m.uri, loc.value());
                return new Target(What.IMPORT_LOCATION, t, null, -1, List.of(), List.of(), null, imp, target == null ? List.of() : List.of(target));
            }
        }
        return null;
    }
}
