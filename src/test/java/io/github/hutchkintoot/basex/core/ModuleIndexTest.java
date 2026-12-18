package io.github.hutchkintoot.basex.core;

import io.github.hutchkintoot.basex.core.ModuleIndex.Def;
import io.github.hutchkintoot.basex.core.XqModule.DeclKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ModuleIndexTest {

    static final Path EXAMPLES = Path.of("src/test/resources/examples").toAbsolutePath().normalize();
    static final String UTIL = "urn:example:util";
    Workspace ws;
    BaseXEnv env;
    ModuleIndex index;

    @BeforeEach
    void setUp() {
        ws = new Workspace();
        ws.addRoot(EXAMPLES);
        env = new BaseXEnv();
        index = new ModuleIndex(ws, env);
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    URI uri(String rel) {
        return Workspace.norm(EXAMPLES.resolve(rel).toUri());
    }

    Workspace.Module open(String rel, String text) {
        ws.setOpen(uri(rel), text);
        return ws.module(uri(rel));
    }

    static List<String> names(List<Def> defs) {
        return defs.stream().map(d -> (d.kind() == DeclKind.VARIABLE ? "$" : "") + d.name().local() + (d.kind() == DeclKind.FUNCTION ? "#" + d.decl().maxArity() : "")).toList();
    }

    @Test
    void prefixesComeFromBaseXAndTheModule() {
        Workspace.Module m = open("a.xq", "declare namespace x = 'urn:x';\nimport module namespace u = 'urn:example:util' at 'lib/util.xqm';\n1");
        var p = index.prefixes(m);
        assertEquals("http://basex.org/modules/db", p.get("db"));
        assertEquals(ModuleIndex.FN_URI, p.get("fn"));
        assertEquals("urn:x", p.get("x"));
        assertEquals(UTIL, p.get("u"));
        assertEquals(new QName(ModuleIndex.FN_URI, "count"), index.functionName(m, "count"));
        assertEquals(new QName("urn:x", "f"), index.functionName(m, "Q{urn:x}f"));
        assertNull(index.functionName(m, "nope:f"));
        assertEquals(new QName("", "v"), index.variableName(m, "$v"));
    }

    @Test
    void namesMatchByUriNotPrefix() {
        // the library says u:greet, the importer calls it x:greet
        Workspace.Module m = open("a.xq", "import module namespace x = 'urn:example:util' at 'lib/util.xqm';\nx:greet('you')");
        List<Def> f = index.functions(m, index.functionName(m, "x:greet"), 1);
        assertEquals(1, f.size());
        assertEquals("u:greet", f.get(0).decl().name());
        assertEquals(uri("lib/util.xqm"), f.get(0).module().uri);
        assertEquals("Greets someone.", f.get(0).doc());
        assertNotNull(index.variable(m, index.variableName(m, "$x:greeting")));
    }

    @Test
    void visibleHidesPrivateAndNonImported() {
        Workspace.Module m = open("a.xq", "import module namespace u = 'urn:example:util' at 'lib/util.xqm';\n"
                + "declare function local:mine() { 1 };\n1");
        List<String> v = names(index.visible(m));
        assertEquals(List.of("mine#0", "$greeting", "greet#1", "shout#2", "hello#1"), v);
        // inside the library itself, its private function is visible
        assertTrue(names(index.visible(ws.module(uri("lib/util.xqm")))).contains("secret#0"));
    }

    @Test
    void arityRangesFromDefaultValues() {
        Workspace.Module m = ws.module(uri("main.xq"));
        QName shout = new QName(UTIL, "shout");
        assertEquals(1, index.functions(m, shout, 1).size());
        assertEquals(1, index.functions(m, shout, 2).size());
        assertEquals(0, index.functions(m, shout, 3).size());
        assertEquals(1, index.functions(m, shout, -1).size());
    }

    @Test
    void oneNamespaceInSeveralFiles() {
        Workspace.Module m = open("a.xq", "import module namespace s = 'urn:example:split' at 'lib/split-a.xqm', 'lib/split-b.xqm';\ns:a()");
        assertEquals(List.of("a#0", "$b", "b#0"), names(index.visible(m)));
        assertEquals(2, index.workspaceLibraries().get("urn:example:split").size());
        assertEquals(2, index.libraries("urn:example:split").size());
    }

    @Test
    void unsavedLibraryBufferWins() {
        open("lib/util.xqm", "module namespace u = 'urn:example:util';\ndeclare function u:fresh() { 1 };");
        Workspace.Module m = ws.module(uri("main.xq"));
        assertEquals(List.of("$title", "fresh#0"), names(index.visible(m)));
    }

    @Test
    void importWithoutLocationUsesTheBaseXRepository() throws Exception {
        // a plain module file in the repository, where BaseX looks for it
        String ns = "http://example.org/repo/hello";
        Path repo = Path.of(env.context().soptions.get(org.basex.core.StaticOptions.REPOPATH));
        Path file = repo.resolve(org.basex.util.Strings.uri2path(ns) + ".xqm");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "module namespace h = '" + ns + "';\ndeclare function h:hi() { 'hi' };");
        try {
            Workspace.Module m = open("a.xq", "import module namespace hello = '" + ns + "';\nhello:hi()");
            List<Def> f = index.functions(m, index.functionName(m, "hello:hi"), 0);
            assertEquals(1, f.size());
            assertEquals(Workspace.norm(file.toUri()), f.get(0).module().uri);
            assertEquals(List.of(), new Validator(ws, env).validate(m.uri), "BaseX finds it too");
            assertEquals(1, index.libraries(ns).size());
        } finally {
            Files.delete(file);
        }
    }

    @Test
    void unresolvableImportsGiveNothing() {
        Workspace.Module m = open("a.xq", "import module namespace n = 'urn:nowhere';\n"
                + "import module namespace w = 'urn:example:util' at 'lib/missing.xqm';\n"
                + "import module namespace s = 'urn:other' at 'lib/split-a.xqm';\n1");
        for (ModuleIndex.Resolved r : index.imports(m)) assertEquals(List.of(), r.modules(), r.imp().toString());
    }

    @Test
    void defaultFunctionNamespace() {
        Workspace.Module m = open("a.xq", "declare default function namespace 'urn:mine';\ndeclare function f() { 1 };\nf()");
        assertEquals(new QName("urn:mine", "f"), index.functionName(m, "f"));
        assertEquals(1, index.functions(m, new QName("urn:mine", "f"), 0).size());
    }
}
