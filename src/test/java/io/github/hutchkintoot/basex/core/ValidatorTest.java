package io.github.hutchkintoot.basex.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ValidatorTest {

    static final Path EXAMPLES = Path.of("src/test/resources/examples").toAbsolutePath().normalize();
    Workspace ws;
    Validator validator;

    @BeforeEach
    void setUp() {
        ws = new Workspace();
        ws.addRoot(EXAMPLES);
        validator = new Validator(ws);
    }

    @AfterEach
    void tearDown() {
        validator.close();
    }

    URI uri(String rel) {
        return Workspace.norm(EXAMPLES.resolve(rel).toUri());
    }

    List<Validator.Problem> check(String rel, String text) {
        ws.setOpen(uri(rel), text);
        return validator.validate(uri(rel));
    }

    /** The single problem, and the source text it covers. */
    static String marked(String text, List<Validator.Problem> ps) {
        assertEquals(1, ps.size(), ps.toString());
        return text.substring(ps.get(0).start(), ps.get(0).end());
    }

    @Test
    void examplesAreValid() {
        assertEquals(List.of(), validator.validate(uri("main.xq")));
        assertEquals(List.of(), validator.validate(uri("lib/util.xqm")));
    }

    @Test
    void undeclaredVariableIsMarked() {
        String q = "let $x := 1\nreturn $x + $missing";
        List<Validator.Problem> ps = check("scratch/a.xq", q);
        assertEquals("$missing", marked(q, ps));
        assertEquals("XPST0008", ps.get(0).code());
    }

    @Test
    void unknownFunctionMarksItsName() {
        String q = "xs:foo('a'), fn:string-join(1, 2, 3, 4)";
        assertEquals("xs:foo", marked(q, check("scratch/a.xq", q)));
        String q2 = "string-join(1, 2, 3, 4)";
        assertEquals("string-join", marked(q2, check("scratch/a.xq", q2)));
    }

    @Test
    void syntaxErrorAtEndMarksTheLastToken() {
        String q = "for $x in (1, 2)\nreturn $x +";
        assertEquals("+", marked(q, check("scratch/a.xq", q)));
        String q2 = "for $x in (1, 2\nreturn $x";
        assertEquals("return", marked(q2, check("scratch/a.xq", q2)));
    }

    @Test
    void columnsCountCodePoints() {
        String q = "'𝄞𝄞' || $nope";
        assertEquals("$nope", marked(q, check("scratch/a.xq", q)));
    }

    @Test
    void errorsInConstructorsAndLibraryModules() {
        String q = "<a b=\"{ $nope }\"/>";
        assertEquals("$nope", marked(q, check("scratch/a.xq", q)));
        String lib = "module namespace z = 'urn:z';\ndeclare function z:f() { z:g() };";
        assertEquals("z:g", marked(lib, check("scratch/z.xqm", lib)));
    }

    @Test
    void compilationFindsTypeErrors() {
        String q = "declare function local:f($a as xs:integer) { $a };\nlocal:f('x')";
        List<Validator.Problem> ps = check("scratch/a.xq", q);
        assertEquals(1, ps.size());
        assertEquals("XPTY0004", ps.get(0).code());
        validator.setCompile(false);
        assertEquals(List.of(), check("scratch/a.xq", q));
    }

    @Test
    void unsavedImportedModuleIsUsed() {
        String main = "import module namespace u = 'urn:example:util' at 'lib/util.xqm';\nu:brandNew()";
        assertEquals("u:brandNew", marked(main, check("main2.xq", main)));
        ws.setOpen(uri("lib/util.xqm"), "module namespace u = 'urn:example:util';\ndeclare function u:brandNew() { 1 };");
        assertEquals(List.of(), validator.validate(uri("main2.xq")));
    }

    @Test
    void errorInImportedModuleIsReportedOnTheImport() {
        ws.setOpen(uri("lib/util.xqm"), "module namespace u = 'urn:example:util';\ndeclare function u:greet($n) { $oops };");
        String main = "import module namespace u = 'urn:example:util' at 'lib/util.xqm';\nu:greet(1)";
        List<Validator.Problem> ps = check("main2.xq", main);
        assertEquals("'lib/util.xqm'", marked(main, ps));
        assertTrue(ps.get(0).message().startsWith("In imported module lib/util.xqm:2:"), ps.get(0).message());
        assertTrue(ps.get(0).message().contains("$oops"));
    }

    @Test
    void namesInMessages() {
        assertTrue(Validator.namesIn("Undeclared variable: $y.").contains("$y"));
        assertTrue(Validator.namesIn("Unknown function: Q{urn:x}f.").contains("Q{urn:x}f"));
        assertTrue(Validator.namesIn("Namespace prefix not declared: unknown.").contains("unknown:"));
        assertTrue(Validator.namesIn("Module not found: urn:nope.").contains("urn:nope"));
    }

    @Test
    void unknownPrefixAndMissingModule() {
        String q = "unknown:g()";
        assertEquals("unknown:g", marked(q, check("scratch/a.xq", q)));
        String q2 = "import module namespace x = 'urn:nope';\n1";
        assertEquals("'urn:nope'", marked(q2, check("scratch/a.xq", q2)));
    }
}
