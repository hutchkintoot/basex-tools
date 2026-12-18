package io.github.hutchkintoot.basex.lsp;

import io.github.hutchkintoot.basex.core.BaseXEnv;
import io.github.hutchkintoot.basex.core.Builtins;
import io.github.hutchkintoot.basex.core.ModuleIndex;
import io.github.hutchkintoot.basex.core.Workspace;
import org.eclipse.lsp4j.CompletionItem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CompleterTest {

    static final Path EXAMPLES = Path.of("src/test/resources/examples").toAbsolutePath().normalize();
    Workspace ws;
    BaseXEnv env;
    Completer completer;

    @BeforeEach
    void setUp() {
        ws = new Workspace();
        ws.addRoot(EXAMPLES);
        env = new BaseXEnv();
        completer = new Completer(ws, new ModuleIndex(ws, env), Builtins.get());
    }

    @AfterEach
    void tearDown() {
        env.close();
    }

    URI uri(String rel) {
        return Workspace.norm(EXAMPLES.resolve(rel).toUri());
    }

    List<CompletionItem> items(String textWithCursor) {
        int offset = textWithCursor.indexOf('|');
        ws.setOpen(uri("a.xq"), textWithCursor.replace("|", ""));
        return completer.complete(ws.module(uri("a.xq")), offset);
    }

    List<String> labels(String textWithCursor) {
        return items(textWithCursor).stream().map(CompletionItem::getLabel).toList();
    }

    CompletionItem item(String textWithCursor, String label) {
        return items(textWithCursor).stream().filter(c -> c.getLabel().equals(label)).findFirst()
                .orElseThrow(() -> new AssertionError(label + " not offered"));
    }

    static final String IMPORT = "import module namespace x = 'urn:example:util' at 'lib/util.xqm';\n";

    @Test
    void variablesInScopeAndGlobals() {
        List<String> l = labels(IMPORT + "declare variable $g := 1;\nfor $item in 1 to 3 let $n := 2 return $|");
        assertEquals(List.of("$n", "$item", "$g", "$x:greeting"), l);
        assertEquals("$item", item(IMPORT + "for $item in 1 return $it|", "$item").getTextEdit().getLeft().getNewText());
    }

    @Test
    void functionsOfAPrefixUseTheModulesOwnPrefix() {
        List<String> l = labels(IMPORT + "x:|");
        assertEquals(List.of("x:greet", "x:shout", "x:hello"), l, "public functions only, named with x:");
        CompletionItem greet = item(IMPORT + "x:gr|", "x:greet");
        assertEquals("x:greet(${1:\\$name})", greet.getTextEdit().getLeft().getNewText());
        assertEquals("x:greet($name as xs:string) as xs:string", greet.getDetail());
        assertEquals("x:greet", item(IMPORT + "x:gr|('a')", "x:greet").getTextEdit().getLeft().getNewText(), "no second parentheses");
    }

    @Test
    void builtinFunctionsOfAPrefix() {
        List<String> l = labels("db:|");
        assertTrue(l.contains("db:get"), l.toString());
        CompletionItem get = item("db:g|", "db:get");
        assertEquals("db:get(${1:\\$database})", get.getTextEdit().getLeft().getNewText());
        assertTrue(get.getDocumentation().getRight().getValue().contains("Database_Functions#db:get"));
        assertEquals(List.of(), labels("unknown:|"));
    }

    @Test
    void bareNames() {
        List<String> l = labels(IMPORT + "declare function local:mine() { 1 };\nstr|");
        assertTrue(l.contains("string-join"), "fn functions unprefixed");
        assertTrue(l.contains("local:mine"));
        assertTrue(l.contains("x:greet"));
        assertTrue(l.contains("for"));
        assertTrue(l.contains("db:"), "prefixes");
        assertFalse(l.contains("declare function"), "no prolog keywords in the body");
    }

    @Test
    void prologKeywords() {
        List<String> l = labels("module namespace m = 'urn:m';\n|");
        assertTrue(l.contains("declare function"));
        assertFalse(l.contains("for"), "no expressions between declarations");
        List<String> inBody = labels("module namespace m = 'urn:m';\ndeclare function m:f() { | };");
        assertTrue(inBody.contains("for"));
        assertTrue(labels("dec|").contains("declare function"), "start of a main module");
    }

    @Test
    void annotations() {
        List<String> l = labels("declare %|");
        assertTrue(l.containsAll(List.of("private", "rest:path", "rest:GET")), l.toString());
        // the rest come from BaseX itself
        assertTrue(l.containsAll(List.of("basex:memo", "unit:test", "output:indent")), l.toString());
        assertEquals(1, l.stream().filter("private"::equals).count(), "no duplicates");
        assertEquals("rest:path(\"${1:/path}\")", item("declare %|", "rest:path").getTextEdit().getLeft().getNewText());
        assertEquals("output:indent(\"${1:value}\")", item("declare %|", "output:indent").getTextEdit().getLeft().getNewText());
        assertEquals("unit:test", item("declare %|", "unit:test").getTextEdit().getLeft().getNewText());
    }

    @Test
    void nothingInCommentsStringsAndConstructorText() {
        assertEquals(List.of(), labels("(: $| :) 1"));
        assertEquals(List.of(), labels("'abc|'"));
        assertEquals(List.of(), labels("<p>some te|xt</p>"));
        assertEquals(List.of(), labels("<p cla|ss='a'/>"));
        assertFalse(labels("let $v := 1 return <p>{ $| }</p>").isEmpty(), "but in enclosed expressions");
    }

    @Test
    void importUrisAndLocations() {
        CompletionItem u = item("import module namespace s = '|';", "urn:example:split");
        assertEquals("'urn:example:split' at 'lib/split-a.xqm', 'lib/split-b.xqm'", u.getTextEdit().getLeft().getNewText());
        List<String> locs = labels("import module namespace x = 'urn:example:util' at '|';");
        assertTrue(locs.contains("lib/util.xqm"), locs.toString());
        CompletionItem loc = item("import module namespace x = 'urn:example:util' at 'lib/u|';", "lib/util.xqm");
        assertEquals("0lib/util.xqm", loc.getSortText(), "matching namespace first");
    }

    @Test
    void plainTextForClientsWithoutSnippets() {
        CompletionItem greet = item(IMPORT + "x:gr|", "x:greet");
        LspUtil.toPlainText(greet);
        assertEquals("x:greet($name)", greet.getTextEdit().getLeft().getNewText());
    }

    @Test
    void databaseNamesAndPaths() throws Exception {
        var ctx = env.context();
        new org.basex.core.cmd.CreateDB("bt-books", "<a/>").execute(ctx);
        new org.basex.core.cmd.Put("x/y/one.xml", "<b/>").execute(ctx);
        new org.basex.core.cmd.Put("x/two.xml", "<c/>").execute(ctx);
        new org.basex.core.cmd.Close().execute(ctx);
        try {
            completer = new Completer(ws, new ModuleIndex(ws, env), Builtins.get(),
                    new io.github.hutchkintoot.basex.core.Databases(ctx), m -> null);
            assertTrue(labels("db:get('bt-|')").contains("bt-books"));
            assertTrue(labels("declare namespace d = 'http://basex.org/modules/db'; d:list(\"|\")").contains("bt-books"), "by namespace, not prefix");
            assertEquals(List.of("bt-books.xml", "x/"), labels("db:get('bt-books', '|')").stream().sorted().toList());
            List<CompletionItem> sub = items("db:get('bt-books', 'x/|')");
            assertEquals(List.of("two.xml", "y/"), sub.stream().map(CompletionItem::getLabel).toList().stream().sorted().toList());
            assertEquals(List.of(), items("db:get('bt-books', ('|'))"), "not a plain literal argument");
            assertEquals(List.of(), items("concat(db:get('bt-books', 'x'), '|')"), "not an argument of db:get");
            assertEquals(List.of(), items("upper-case('|')"));
        } finally {
            new org.basex.core.cmd.DropDB("bt-books").execute(ctx);
        }
    }
}
