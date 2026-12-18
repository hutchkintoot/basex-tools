package io.github.hutchkintoot.basex.lsp;

import io.github.hutchkintoot.basex.core.Builtins;
import io.github.hutchkintoot.basex.core.Compat;
import io.github.hutchkintoot.basex.core.Databases;
import io.github.hutchkintoot.basex.core.QName;
import io.github.hutchkintoot.basex.core.RunConfig;
import io.github.hutchkintoot.basex.core.ModuleIndex;
import io.github.hutchkintoot.basex.core.ModuleIndex.Def;
import io.github.hutchkintoot.basex.core.Scope;
import io.github.hutchkintoot.basex.core.Workspace;
import io.github.hutchkintoot.basex.core.Workspace.Module;
import io.github.hutchkintoot.basex.core.XqLexer;
import io.github.hutchkintoot.basex.core.XqLexer.Kind;
import io.github.hutchkintoot.basex.core.XqLexer.Token;
import io.github.hutchkintoot.basex.core.XqModule;
import io.github.hutchkintoot.basex.core.XqModule.DeclKind;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.InsertTextFormat;
import org.eclipse.lsp4j.MarkupContent;
import org.eclipse.lsp4j.MarkupKind;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.TextEdit;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Completion: variables in scope after '$', a namespace's functions after 'prefix:', functions,
 * prefixes and keywords for a bare name, annotations after '%', module URIs and locations in imports.
 * Items are snippets (with placeholders for required arguments); see {@link LspUtil#toPlainText}.
 */
final class Completer {

    private final Workspace ws;
    private final ModuleIndex index;
    private final Builtins builtins;

    private final Databases databases;
    private final java.util.function.Function<Module, RunConfig.Server> serverFor;

    Completer(Workspace ws, ModuleIndex index, Builtins builtins) {
        this(ws, index, builtins, null, m -> null);
    }

    /**
     * @param databases  where database names and resource paths come from; null for none
     * @param serverFor  the BaseX server a module's project is configured with, or null for local databases
     */
    Completer(Workspace ws, ModuleIndex index, Builtins builtins, Databases databases,
              java.util.function.Function<Module, RunConfig.Server> serverFor) {
        this.ws = ws;
        this.index = index;
        this.builtins = builtins;
        this.databases = databases;
        this.serverFor = serverFor;
    }

    List<CompletionItem> complete(Module m, int offset) {
        Token t = containing(m.xq.tokens, offset);
        if (t != null) {
            switch (t.kind()) {
                case COMMENT, PRAGMA, XML_TAG, XML_ATTR, XML_TEXT, NUMBER -> {
                    return List.of();
                }
                case STRING -> {
                    return inString(m, t, offset);
                }
                default -> {
                }
            }
        }
        if (inStartTag(m, offset)) return List.of();
        int ws0 = wordStart(m.text, offset);
        String word = m.text.substring(ws0, offset);
        Range range = LspUtil.range(m, ws0, offset);
        boolean callFollows = followedByParen(m.text, offset);
        Token prev = previous(m.xq.code, ws0);

        if (prev != null && prev.is("%") && prev.end() == ws0) return annotations(range);
        if (word.startsWith("$")) return variables(m, offset, range);
        int colon = word.indexOf(':');
        if (colon > 0) return functionsInPrefix(m, word.substring(0, colon), range, callFollows);
        List<CompletionItem> out = new ArrayList<>();
        boolean inDeclaration = insideDeclarationBody(m, offset);
        // the first word of a main module's body may still become a declaration
        boolean prolog = !inDeclaration && (m.xq.isLibrary() || ws0 < m.xq.bodyStart
                || ws0 == m.xq.bodyStart && PROLOG_WORDS.stream().anyMatch(w -> w.startsWith(word)));
        boolean expression = inDeclaration || (!m.xq.isLibrary() && ws0 >= m.xq.bodyStart);
        if (prolog) out.addAll(prologKeywords(range));
        if (expression) {
            out.addAll(expressionKeywords(range));
            out.addAll(functions(m, index.defaultFunctionNamespace(m), true, range, callFollows));
            out.addAll(userFunctions(m, null, range, callFollows));
            out.addAll(prefixes(m, range));
        }
        return out;
    }

    // ------------------------------------------------------------------ context

    /** The token that contains the offset, or an unterminated string or comment it ends. */
    private static Token containing(List<Token> tokens, int offset) {
        for (Token t : tokens) {
            if (t.start() >= offset) break;
            if (offset < t.end()) return t;
            if (offset == t.end() && !terminated(t)) return t;
            if (offset == t.end() && t.kind() == Kind.XML_TEXT) return t;
        }
        return null;
    }

    private static boolean terminated(Token t) {
        String s = t.text();
        return switch (t.kind()) {
            case STRING -> s.length() >= 2 && (s.charAt(0) == '"' || s.charAt(0) == '\'') && s.charAt(s.length() - 1) == s.charAt(0);
            case COMMENT -> s.endsWith(":)");
            case PRAGMA -> s.endsWith("#)");
            default -> true;
        };
    }

    /** Between an element name and the end of its start tag (attribute names, not code). */
    private static boolean inStartTag(Module m, int offset) {
        Token last = null;
        for (Token t : m.xq.tokens) {
            if (t.start() >= offset) break;
            last = t;
        }
        if (last == null || (last.kind() != Kind.XML_TAG && last.kind() != Kind.XML_ATTR)) return false;
        String between = m.text.substring(last.end(), offset);
        return between.indexOf('>') < 0 && between.indexOf('{') < 0;
    }

    /** Start of the name being typed: name characters, ':' and a leading '$'. */
    static int wordStart(String text, int offset) {
        int i = offset;
        while (i > 0) {
            int c = text.codePointBefore(i);
            if (XqLexer.isNameChar(c) || c == ':') i -= Character.charCount(c);
            else break;
        }
        if (i > 0 && text.charAt(i - 1) == '$') i--;
        return i;
    }

    private static boolean followedByParen(String text, int offset) {
        int i = offset;
        while (i < text.length() && XqLexer.isNameChar(text.codePointAt(i))) i++;
        return i < text.length() && text.charAt(i) == '(';
    }

    private static Token previous(List<Token> code, int offset) {
        Token p = null;
        for (Token t : code) {
            if (t.start() >= offset) break;
            p = t;
        }
        return p;
    }

    private static boolean insideDeclarationBody(Module m, int offset) {
        for (XqModule.Decl d : m.xq.decls) {
            if (d.start() < offset && offset < d.end() && (d.kind() == DeclKind.FUNCTION || d.kind() == DeclKind.VARIABLE)) {
                return offset > d.nameEnd();
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ items

    private List<CompletionItem> variables(Module m, int offset, Range range) {
        List<CompletionItem> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        List<Scope.Binding> locals = Scope.at(m, offset);
        for (int i = locals.size() - 1; i >= 0; i--) {
            Scope.Binding b = locals.get(i);
            if (!seen.add(b.var().text())) continue;
            CompletionItem ci = item(b.var().text(), CompletionItemKind.Variable, b.how().equals("param") ? "parameter" : b.how() + " variable", range, b.var().text());
            ci.setSortText("0" + ci.getLabel());
            out.add(ci);
        }
        Map<String, String> prefixOf = prefixFor(m);
        for (Def d : index.visible(m)) {
            if (d.kind() != DeclKind.VARIABLE) continue;
            String lexical = "$" + lexical(d, prefixOf);
            if (lexical.equals("$null") || !seen.add(lexical)) continue;
            CompletionItem ci = item(lexical, CompletionItemKind.Variable, d.decl().type() == null ? "global variable" : "as " + d.decl().type(), range, lexical);
            ci.setDocumentation(doc(d));
            ci.setSortText("1" + ci.getLabel());
            out.add(ci);
        }
        return out;
    }

    private List<CompletionItem> functionsInPrefix(Module m, String prefix, Range range, boolean callFollows) {
        String uri = index.prefixes(m).get(prefix);
        if (uri == null) return List.of();
        List<CompletionItem> out = new ArrayList<>(functions(m, uri, false, range, callFollows));
        out.addAll(userFunctions(m, uri, range, callFollows));
        return out;
    }

    /** Built-in functions of a namespace, named with the module's prefix for it (or unprefixed). */
    private List<CompletionItem> functions(Module m, String uri, boolean unprefixed, Range range, boolean callFollows) {
        String prefix = unprefixed ? null : prefixFor(m).get(uri);
        if (!unprefixed && prefix == null) return List.of();
        List<CompletionItem> out = new ArrayList<>();
        for (Builtins.Fn f : builtins.inNamespace(uri)) {
            String label = prefix == null ? f.name().local() : prefix + ":" + f.name().local();
            CompletionItem ci = item(label, CompletionItemKind.Function, f.signature(), range,
                    callFollows ? label : call(label, f.params().subList(0, Math.min(f.minArity(), f.params().size()))));
            if (!callFollows) ci.setInsertTextFormat(InsertTextFormat.Snippet);
            if (f.docUrl() != null) ci.setDocumentation(markdown("[Documentation](" + f.docUrl() + ")"));
            ci.setSortText("3" + label);
            out.add(ci);
        }
        return out;
    }

    /** User-defined functions visible in the module, of one namespace or all. */
    private List<CompletionItem> userFunctions(Module m, String uri, Range range, boolean callFollows) {
        Map<String, String> prefixOf = prefixFor(m);
        List<CompletionItem> out = new ArrayList<>();
        for (Def d : index.visible(m)) {
            if (d.kind() != DeclKind.FUNCTION || (uri != null && !d.name().uri().equals(uri))) continue;
            String label = lexical(d, prefixOf);
            if (label == null) continue;
            List<String> required = d.decl().params().stream().filter(p -> !p.optional()).map(XqModule.Param::name).toList();
            CompletionItem ci = item(label, CompletionItemKind.Function, signature(label, d), range,
                    callFollows ? label : call(label, required));
            if (!callFollows) ci.setInsertTextFormat(InsertTextFormat.Snippet);
            ci.setDocumentation(doc(d));
            ci.setSortText("2" + label);
            out.add(ci);
        }
        return out;
    }

    private List<CompletionItem> prefixes(Module m, Range range) {
        List<CompletionItem> out = new ArrayList<>();
        for (var e : index.prefixes(m).entrySet()) {
            CompletionItem ci = item(e.getKey() + ":", CompletionItemKind.Module, e.getValue(), range, e.getKey() + ":");
            ci.setSortText("4" + e.getKey());
            out.add(ci);
        }
        return out;
    }

    private static final List<String> PROLOG_WORDS = List.of("declare", "import", "module", "xquery");

    private static final String[][] PROLOG = {
            {"declare function", "declare function ${1:local:name}($2) {\n  $0\n};"},
            {"declare variable", "declare variable \\$${1:name} := $0;"},
            {"declare namespace", "declare namespace ${1:prefix} = \"${2:uri}\";"},
            {"import module", "import module namespace ${1:prefix} = \"${2:uri}\"${3: at \"${4:file.xqm}\"};"},
            {"declare option", "declare option ${1:output:method} \"${2:xml}\";"},
            {"declare context value", "declare context value := $0;"},
            {"module namespace", "module namespace ${1:prefix} = \"${2:uri}\";"},
    };

    private static final String[][] EXPRESSION = {
            {"for", "for \\$${1:x} in ${2:expr}\nreturn $0"},
            {"let", "let \\$${1:x} := ${2:expr}\nreturn $0"},
            {"if", "if ($1) then $2 else $0"},
            {"switch", "switch ($1)\n  case $2 return $3\n  default return $0"},
            {"typeswitch", "typeswitch ($1)\n  case \\$${2:x} as ${3:type} return $4\n  default return $0"},
            {"try", "try {\n  $1\n} catch * {\n  $0\n}"},
            {"some", "some \\$${1:x} in ${2:expr} satisfies $0"},
            {"every", "every \\$${1:x} in ${2:expr} satisfies $0"},
            {"return", "return $0"}, {"where", "where $0"}, {"order by", "order by $0"}, {"group by", "group by $0"},
            {"count", "count \\$${1:n}"}, {"then", "then $0"}, {"else", "else $0"}, {"satisfies", "satisfies $0"},
            {"insert node", "insert node $1 into $0"}, {"delete node", "delete node $0"},
            {"replace node", "replace node $1 with $0"}, {"replace value of node", "replace value of node $1 with $0"},
            {"rename node", "rename node $1 as $0"},
            {"copy", "copy \\$${1:c} := $2\nmodify $3\nreturn $0"},
            {"function", "function(\\$${1:x}) { $0 }"},
            {"instance of", "instance of $0"}, {"cast as", "cast as $0"}, {"treat as", "treat as $0"},
    };

    private static List<CompletionItem> prologKeywords(Range range) {
        return keywords(PROLOG, range);
    }

    private static List<CompletionItem> expressionKeywords(Range range) {
        return keywords(EXPRESSION, range);
    }

    private static List<CompletionItem> keywords(String[][] list, Range range) {
        List<CompletionItem> out = new ArrayList<>();
        for (String[] k : list) {
            CompletionItem ci = item(k[0], CompletionItemKind.Keyword, null, range, k[1]);
            ci.setInsertTextFormat(InsertTextFormat.Snippet);
            ci.setSortText("1" + k[0]);
            out.add(ci);
        }
        return out;
    }

    /** Hand-written snippets for annotations whose arguments deserve better placeholders than "value". */
    private static final String[][] ANNOTATION_SNIPPETS = {
            {"private", "private"}, {"public", "public"}, {"updating", "updating"},
            {"rest:path", "rest:path(\"${1:/path}\")"}, {"rest:GET", "rest:GET"}, {"rest:POST", "rest:POST"},
            {"rest:PUT", "rest:PUT"}, {"rest:DELETE", "rest:DELETE"}, {"rest:HEAD", "rest:HEAD"},
            {"rest:produces", "rest:produces(\"${1:application/json}\")"}, {"rest:consumes", "rest:consumes(\"${1:application/json}\")"},
            {"rest:query-param", "rest:query-param(\"${1:name}\", \"{\\$${2:name}}\")"},
            {"rest:form-param", "rest:form-param(\"${1:name}\", \"{\\$${2:name}}\")"},
            {"rest:header-param", "rest:header-param(\"${1:name}\", \"{\\$${2:name}}\")"},
            {"rest:cookie-param", "rest:cookie-param(\"${1:name}\", \"{\\$${2:name}}\")"},
            {"rest:error", "rest:error(\"${1:*}\")"}, {"output:method", "output:method(\"${1:json}\")"},
            {"basex:inline", "basex:inline"}, {"basex:lazy", "basex:lazy"}, {"basex:lock", "basex:lock(\"${1:name}\")"},
            {"perm:allow", "perm:allow(\"${1:group}\")"}, {"perm:check", "perm:check(\"${1:/path}\", \"{\\$${2:perm}}\")"},
            {"ws:connect", "ws:connect(\"${1:/path}\")"}, {"ws:message", "ws:message(\"${1:/path}\", \"{\\$${2:message}}\")"},
            {"ws:close", "ws:close(\"${1:/path}\")"},
    };

    /**
     * The annotations of the BaseX in use, so that new ones appear without a change here:
     * the hand-written snippet if there is one, else placeholders for the required arguments.
     */
    private static final String[][] ANNOTATIONS = annotationList();

    private static String[][] annotationList() {
        Map<String, String> snippets = new LinkedHashMap<>();
        for (String[] a : ANNOTATION_SNIPPETS) snippets.put(a[0], a[1]);
        Map<String, String> out = new LinkedHashMap<>();
        try {
            for (org.basex.query.ann.Annotation a : org.basex.query.ann.Annotation.values()) {
                String name = org.basex.util.Token.string(a.name.string());
                if (name.startsWith("xq:")) name = name.substring(3);
                String snippet = snippets.get(name);
                if (snippet == null) {
                    StringBuilder sb = new StringBuilder(name);
                    int required = a.minMax[0];
                    for (int i = 0; i < required; i++) {
                        sb.append(i == 0 ? "(" : ", ");
                        var type = i < a.params.length ? a.params[i] : a.params[a.params.length - 1];
                        boolean string = type.toString().equals("xs:string");
                        sb.append(string ? "\"${" + (i + 1) + ":value}\"" : "${" + (i + 1) + ":1}");
                    }
                    if (required > 0) sb.append(')');
                    snippet = sb.toString();
                }
                out.put(name, snippet);
            }
        } catch (RuntimeException | LinkageError e) {
            Compat.degraded("the list of annotations from BaseX", e);
            out.clear();
        }
        if (out.isEmpty()) out.putAll(snippets);
        return out.entrySet().stream().map(e -> new String[] {e.getKey(), e.getValue()}).toArray(String[][]::new);
    }

    private static List<CompletionItem> annotations(Range range) {
        return keywords(ANNOTATIONS, range).stream().peek(ci -> ci.setKind(CompletionItemKind.Property)).toList();
    }

    // ------------------------------------------------------------------ strings in imports

    private List<CompletionItem> inString(Module m, Token t, int offset) {
        for (XqModule.Import imp : m.xq.imports) {
            if (imp.schema()) continue;
            if (imp.uri() != null && imp.uri().start() == t.start()) return moduleUris(m, imp, t);
            for (XqModule.Literal loc : imp.locations()) if (loc.start() == t.start()) return locations(m, imp, t);
        }
        // a location being typed after "at", not yet a complete import
        Token prev = previous(m.xq.code, t.start());
        if (prev != null && (prev.isName("at") || prev.is(","))) {
            for (XqModule.Import imp : m.xq.imports) if (imp.start() < t.start() && t.start() < imp.end()) return locations(m, imp, t);
        }
        return databaseArgument(m, t, offset);
    }

    // ------------------------------------------------------------------ databases

    /** Names of a built-in function's parameters that take a database name, and a path in it. */
    private static final Set<String> DATABASE_PARAMS = Set.of("database");
    private static final Set<String> PATH_PARAMS = Set.of("path", "source", "target", "dir");

    /** Database names, or resource paths, in a string argument of a built-in function such as db:get. */
    private List<CompletionItem> databaseArgument(Module m, Token t, int offset) {
        if (databases == null || offset <= t.start()) return List.of();
        List<Token> code = m.xq.code;
        int k = code.indexOf(t);
        if (k < 0) return List.of();
        // the enclosing call: the unmatched '(' before the string, and the commas before it
        int depth = 0, arg = 0, open = -1;
        for (int i = k - 1; i >= 0 && open < 0; i--) {
            Token x = code.get(i);
            if (x.is(")") || x.is("]") || x.is("}")) depth++;
            else if (x.is("(") || x.is("[") || x.is("{")) {
                if (depth == 0) {
                    if (!x.is("(")) return List.of();
                    open = i;
                } else depth--;
            } else if (depth == 0 && x.is(",")) arg++;
            else if (depth == 0 && x.is(";")) return List.of();
        }
        if (open <= 0 || code.get(open - 1).kind() != XqLexer.Kind.NAME) return List.of();
        // only a literal as the whole argument: what is typed is the name or path itself
        if (!code.get(k - 1).is("(") && !code.get(k - 1).is(",")) return List.of();
        QName name = index.functionName(m, code.get(open - 1).text());
        if (name == null) return List.of();
        String param = null;
        for (Builtins.Fn f : builtins.lookup(name, -1)) {
            if (arg < f.params().size()) {
                param = f.params().get(arg);
                if (DATABASE_PARAMS.contains(param) || PATH_PARAMS.contains(param)) break;
            }
        }
        if (param == null) return List.of();
        int from = t.start() + 1;
        String typed = m.text.substring(from, Math.min(offset, t.end()));
        if (typed.indexOf(t.text().charAt(0)) >= 0) return List.of(); // the cursor is after the closing quote
        RunConfig.Server server = serverFor.apply(m);
        if (DATABASE_PARAMS.contains(param)) {
            Range range = LspUtil.range(m, from, offset);
            List<CompletionItem> out = new ArrayList<>();
            for (String db : databases.names(server)) {
                out.add(item(db, CompletionItemKind.Folder, server == null ? "database" : "database on " + server, range, db));
            }
            return out;
        }
        if (!PATH_PARAMS.contains(param) || arg == 0) return List.of();
        // the database: a string literal as the first argument
        Token first = code.get(open + 1);
        if (first.kind() != XqLexer.Kind.STRING || !code.get(open + 2).is(",")) return List.of();
        String db = first.value();
        int slash = typed.lastIndexOf('/');
        String folder = typed.substring(0, slash + 1);
        Range range = LspUtil.range(m, from + slash + 1, offset);
        List<CompletionItem> out = new ArrayList<>();
        for (Databases.Entry e : databases.dir(server, db, folder)) {
            CompletionItem ci = item(e.name(), e.dir() ? CompletionItemKind.Folder : CompletionItemKind.File,
                    e.dir() ? "folder in " + db : "resource in " + db, range, e.name());
            out.add(ci);
        }
        return out;
    }

    /** Library module URIs in the workspace; for an import without locations, the location is added. */
    private List<CompletionItem> moduleUris(Module m, XqModule.Import imp, Token t) {
        List<CompletionItem> out = new ArrayList<>();
        Range range = LspUtil.range(m, t.start(), t.end());
        char q = t.text().charAt(0);
        for (var e : index.workspaceLibraries().entrySet()) {
            List<Module> libs = e.getValue().stream().filter(l -> !l.uri.equals(m.uri)).toList();
            if (libs.isEmpty()) continue;
            String insert = q + e.getKey() + q;
            if (imp.locations().isEmpty()) {
                List<String> rels = libs.stream().map(l -> q + relative(m.uri, l.uri) + q).toList();
                insert += " at " + String.join(", ", rels);
            }
            CompletionItem ci = item(e.getKey(), CompletionItemKind.Module, relative(m.uri, libs.get(0).uri), range, insert);
            ci.setFilterText(q + e.getKey());
            out.add(ci);
        }
        return out;
    }

    /** XQuery files relative to the module: those declaring the import's namespace first. */
    private List<CompletionItem> locations(Module m, XqModule.Import imp, Token t) {
        List<CompletionItem> out = new ArrayList<>();
        Range range = LspUtil.range(m, t.start(), t.end());
        char q = t.text().charAt(0);
        String want = imp.uri() == null ? null : imp.uri().value();
        for (URI f : ws.files()) {
            if (f.equals(m.uri)) continue;
            Module lib = ws.module(f);
            if (lib == null || !lib.xq.isLibrary()) continue;
            String rel = relative(m.uri, f);
            boolean match = want != null && want.equals(lib.xq.moduleUri.value());
            CompletionItem ci = item(rel, CompletionItemKind.File, lib.xq.moduleUri.value(), range, q + rel + q);
            ci.setFilterText(q + rel);
            ci.setSortText((match ? "0" : "1") + rel);
            out.add(ci);
        }
        return out;
    }

    static String relative(URI from, URI to) {
        try {
            return Path.of(from).getParent().relativize(Path.of(to)).toString().replace('\\', '/');
        } catch (RuntimeException e) {
            return to.toString();
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Namespace URI → the prefix the module uses for it (its own declarations win over predeclared ones). */
    private Map<String, String> prefixFor(Module m) {
        Map<String, String> out = new LinkedHashMap<>();
        for (var e : index.prefixes(m).entrySet()) out.put(e.getValue(), e.getKey());
        return out;
    }

    /** The name of a declaration as this module writes it, or null if it has no prefix for the namespace. */
    private static String lexical(Def d, Map<String, String> prefixOf) {
        if (d.name().uri().isEmpty()) return d.name().local();
        String p = prefixOf.get(d.name().uri());
        return p == null ? null : p + ":" + d.name().local();
    }

    /** A call snippet with a placeholder for each required parameter. */
    private static String call(String name, List<String> params) {
        StringBuilder sb = new StringBuilder(name).append('(');
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append("${").append(i + 1).append(":\\$").append(params.get(i)).append('}');
        }
        return sb.append(')').append(params.isEmpty() ? "$0" : "").toString();
    }

    static String signature(String label, Def d) {
        StringBuilder sb = new StringBuilder(label).append('(');
        List<XqModule.Param> ps = d.decl().params();
        for (int i = 0; i < ps.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append('$').append(ps.get(i).name());
            if (ps.get(i).type() != null) sb.append(" as ").append(ps.get(i).type());
            if (ps.get(i).optional()) sb.append(" := …");
        }
        sb.append(')');
        if (d.decl().type() != null) sb.append(" as ").append(d.decl().type());
        return sb.toString();
    }

    /** The declaration's xqDoc comment and the file it is in. */
    static Either<String, MarkupContent> doc(Def d) {
        String file = "*" + Path.of(d.module().uri).getFileName() + "*";
        return markdown(d.doc() == null ? file : LspUtil.xqdoc(d.doc()) + "\n\n" + file);
    }

    private static Either<String, MarkupContent> markdown(String md) {
        return Either.forRight(new MarkupContent(MarkupKind.MARKDOWN, md));
    }

    private static CompletionItem item(String label, CompletionItemKind kind, String detail, Range range, String insert) {
        CompletionItem ci = new CompletionItem(label);
        ci.setKind(kind);
        if (detail != null) ci.setDetail(detail);
        ci.setTextEdit(Either.forLeft(new TextEdit(range, insert)));
        return ci;
    }
}
