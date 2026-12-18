package io.github.hutchkintoot.basex.core;

import io.github.hutchkintoot.basex.core.Occurrences.Occurrence;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OccurrencesTest {

    static final Path EXAMPLES = Path.of("src/test/resources/examples").toAbsolutePath().normalize();
    Workspace ws;
    Validator validator;
    Resolver resolver;
    Occurrences occurrences;

    @BeforeEach
    void setUp() {
        ws = new Workspace();
        ws.addRoot(EXAMPLES);
        validator = new Validator(ws);
        BaseXEnv env = new BaseXEnv();
        resolver = new Resolver(new ModuleIndex(ws, env), Builtins.get(), validator::varLinks);
        occurrences = new Occurrences(ws, resolver);
    }

    @AfterEach
    void tearDown() {
        validator.close();
    }

    URI uri(String rel) {
        return Workspace.norm(EXAMPLES.resolve(rel).toUri());
    }

    /** Occurrences of what is at the '|' in a buffer a.xq, as "file:line:column" of their tokens. */
    List<String> at(String textWithCursor) {
        int offset = textWithCursor.indexOf('|');
        ws.setOpen(uri("a.xq"), textWithCursor.replace("|", ""));
        Workspace.Module m = ws.module(uri("a.xq"));
        Resolver.Target t = resolver.at(m, offset);
        assertNotNull(t, "nothing at the cursor");
        return occurrences.of(m, t).stream().map(OccurrencesTest::where).toList();
    }

    static String where(Occurrence o) {
        String file = Path.of(o.module().uri).getFileName().toString();
        return file + ":" + (o.module().lines.line(o.token().start()) + 1) + ":" + (o.module().lines.column(o.token().start()) + 1)
                + (o.isDecl() ? "*" : "");
    }

    @Test
    void shadowedLocalsAreSeparate() {
        String q = "let $a := 1\nreturn (let $a := 2 return $a, $a)";
        // outer $a: its binding and the last reference
        assertEquals(List.of("a.xq:1:5*", "a.xq:2:32"), at(q.replaceFirst("\\$a", "\\$a|")));
        // inner $a: its binding and the reference inside its return
        assertEquals(List.of("a.xq:2:13*", "a.xq:2:28"), at("let $a := 1\nreturn (let $a| := 2 return $a, $a)"));
    }

    @Test
    void localsWithoutBaseXFallBackToTokens() {
        // a syntax error later in the file: BaseX cannot parse it
        assertEquals(List.of("a.xq:1:5*", "a.xq:1:20"), at("let $a| := 1 return $a +"));
    }

    @Test
    void closuresAndParameters() {
        assertEquals(List.of("a.xq:1:5*", "a.xq:1:40"), at("let $n| := 2 return function($x) { $x * $n }(3)"));
        assertEquals(List.of("a.xq:1:26*", "a.xq:1:32"), at("declare function local:f($p|) { $p };\nlocal:f(1)"));
    }

    static final String IMPORT = "import module namespace x = 'urn:example:util' at 'lib/util.xqm';\n";

    @Test
    void globalVariableAcrossModulesAndPrefixes() {
        List<String> occ = at(IMPORT + "$x:greet|ing, let $greeting := 1 return $greeting");
        assertEquals(List.of("util.xqm:6:18*", "util.xqm:10:3", "a.xq:2:1"), occ);
    }

    @Test
    void functionAcrossModulesByArity() {
        List<String> occ = at(IMPORT + "x:gre|et('you'), x:shout('you')");
        assertTrue(occ.contains("util.xqm:9:18*"), occ.toString());
        assertTrue(occ.contains("a.xq:2:1"), occ.toString());
        assertTrue(occ.contains("main.xq:9:34"), "main.xq calls u:greet too: " + occ);
        assertTrue(occ.contains("util.xqm:14:3"), "u:shout calls u:greet: " + occ);
        assertFalse(occ.stream().anyMatch(s -> s.startsWith("a.xq:2:17")), "x:shout is another function");
    }

    @Test
    void builtinCalls() {
        List<String> occ = at("lower-case|('A'), fn:lower-case('B')");
        assertTrue(occ.containsAll(List.of("a.xq:1:1", "a.xq:1:18", "main.xq:8:16")), occ.toString());
    }

    @Test
    void localNameRanges() {
        ws.setOpen(uri("a.xq"), IMPORT + "$x:greeting");
        Workspace.Module m = ws.module(uri("a.xq"));
        Resolver.Target t = resolver.at(m, m.text.length());
        Occurrence o = occurrences.of(m, t).stream().filter(x -> x.module() == m).findFirst().orElseThrow();
        assertEquals("greeting", m.text.substring(o.nameStart(), o.end()));
    }

    @Test
    void newNames() {
        assertEquals("b", Occurrences.newLocalName("$b"));
        assertEquals("welcome", Occurrences.newLocalName("u:welcome"));
        assertEquals("x-1.y", Occurrences.newLocalName("x-1.y"));
        assertNull(Occurrences.newLocalName("1x"));
        assertNull(Occurrences.newLocalName("a b"));
    }
}
