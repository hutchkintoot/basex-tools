package io.github.hutchkintoot.basex.core;

import io.github.hutchkintoot.basex.core.Resolver.Target;
import io.github.hutchkintoot.basex.core.Resolver.What;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ResolverTest {

    static final Path EXAMPLES = Path.of("src/test/resources/examples").toAbsolutePath().normalize();
    Workspace ws;
    BaseXEnv env;
    Resolver resolver;

    @BeforeEach
    void setUp() {
        ws = new Workspace();
        ws.addRoot(EXAMPLES);
        env = new BaseXEnv();
        resolver = new Resolver(new ModuleIndex(ws, env), Builtins.get());
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    URI uri(String rel) {
        return Workspace.norm(EXAMPLES.resolve(rel).toUri());
    }

    /** The target at the '|' in a buffer a.xq next to main.xq. */
    Target at(String textWithCursor) {
        int offset = textWithCursor.indexOf('|');
        ws.setOpen(uri("a.xq"), textWithCursor.replace("|", ""));
        return resolver.at(ws.module(uri("a.xq")), offset);
    }

    static final String IMPORT = "import module namespace x = 'urn:example:util' at 'lib/util.xqm';\n";

    @Test
    void userFunctionCallWithArity() {
        Target t = at(IMPORT + "x:sh|out('a')");
        assertEquals(What.FUNCTION, t.what());
        assertEquals(1, t.arity());
        assertEquals("u:shout", t.defs().get(0).decl().name());
        assertEquals(0, at(IMPORT + "x:shout|('a', 'b', 'c')").defs().size(), "no shout#3");
        assertEquals(1, at(IMPORT + "x:greet|#1").defs().size());
    }

    @Test
    void builtinFunctions() {
        Target t = at("string-jo|in(('a', 'b'), ',')");
        assertEquals(2, t.arity());
        assertEquals(1, t.builtins().size());
        assertTrue(t.builtins().get(0).signature().startsWith("fn:string-join("));
        assertEquals(1, at("db:get|('db')").builtins().size());
        assertEquals(0, at("count|()").arity());
        assertEquals(1, at("count|(f(1, 2))").arity());
    }

    @Test
    void notFunctions() {
        assertNull(at("i|f (1) then 2 else 3"));
        assertNull(at("1 instance of ele|ment()"));
        assertNull(at("/chi|ld::x"));
        assertNull(at("declare %priv|ate function local:f() { 1 }; 1"));
    }

    @Test
    void declarationNameResolvesToItself() {
        Target t = at("declare function local:f|($a) { 1 };\nlocal:f(1)");
        assertEquals(1, t.defs().size());
        assertEquals(uri("a.xq"), t.defs().get(0).module().uri);
    }

    @Test
    void variables() {
        Target local = at("let $v := 1 return $v|");
        assertNotNull(local.local());
        assertEquals("let", local.local().how());
        Target global = at(IMPORT + "$x:greet|ing");
        assertNull(global.local());
        assertEquals("u:greeting", global.defs().get(0).decl().name());
    }

    @Test
    void importStrings() {
        Target loc = at("import module namespace x = 'urn:example:util' at 'lib/ut|il.xqm';\n1");
        assertEquals(What.IMPORT_LOCATION, loc.what());
        assertEquals(List.of(uri("lib/util.xqm")), loc.files());
        Target u = at("import module namespace x = 'urn:exam|ple:util' at 'lib/util.xqm';\n1");
        assertEquals(What.IMPORT_URI, u.what());
        assertEquals(List.of(uri("lib/util.xqm")), u.files());
    }

    @Test
    void unknownPrefix() {
        Target t = at("nope:f|()");
        assertNull(t.name());
    }
}
