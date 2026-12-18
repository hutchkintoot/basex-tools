package io.github.hutchkintoot.basex.core;

import io.github.hutchkintoot.basex.core.XqModule.Decl;
import io.github.hutchkintoot.basex.core.XqModule.DeclKind;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class XqModuleTest {

    @Test
    void libraryProlog() {
        String q = """
                xquery version "3.1";
                module namespace u = "urn:u";
                import module namespace a = "urn:a" at "a.xqm", "a2.xqm";
                import module "urn:b";
                declare namespace x = "urn:x";
                declare option output:method "json";
                declare %private variable $u:v as xs:integer external := 1;
                declare %rest:path("/p/{$id}") %rest:GET function u:f($id as xs:string, $n := 1) as element(a)? { <a/> };
                declare function u:ext() external;
                """;
        XqModule m = XqModule.parse(q);
        assertEquals("3.1", m.version);
        assertTrue(m.isLibrary());
        assertEquals("u", m.modulePrefix);
        assertEquals("urn:u", m.moduleUri.value());
        assertEquals(2, m.imports.size());
        assertEquals("a", m.imports.get(0).prefix());
        assertEquals(List.of("a.xqm", "a2.xqm"), m.imports.get(0).locations().stream().map(XqModule.Literal::value).toList());
        assertNull(m.imports.get(1).prefix());
        assertEquals("urn:b", m.imports.get(1).uri().value());

        Decl ns = m.decls(DeclKind.NAMESPACE).get(0);
        assertEquals("x", ns.name());
        assertEquals("urn:x", ns.value());
        assertEquals("output:method", m.decls(DeclKind.OPTION).get(0).name());

        Decl v = m.decls(DeclKind.VARIABLE).get(0);
        assertEquals("u:v", v.name());
        assertEquals("xs:integer", v.type());
        assertTrue(v.external());
        assertEquals("%private", q.substring(v.annotations().get(0).start(), v.annotations().get(0).end()));
        assertEquals("u:v", q.substring(v.nameStart(), v.nameEnd()));

        Decl f = m.decls(DeclKind.FUNCTION).get(0);
        assertEquals("u:f", f.name());
        assertEquals(1, f.minArity());
        assertEquals(2, f.maxArity());
        assertEquals("xs:string", f.params().get(0).type());
        assertEquals("element(a)?", f.type());
        assertEquals(List.of("/p/{$id}"), f.annotation("rest:path").values());
        assertTrue(q.substring(f.start(), f.end()).endsWith("{ <a/> };"));
        assertTrue(m.decls(DeclKind.FUNCTION).get(1).external());
    }

    @Test
    void mainModuleBodyStart() {
        String q = "declare variable $x := 1;\n(: body :)\n$x + 1";
        XqModule m = XqModule.parse(q);
        assertFalse(m.isLibrary());
        assertEquals(q.indexOf("$x + 1"), m.bodyStart);
    }

    @Test
    void recoversFromMissingSemicolonsAndIncompleteDeclarations() {
        String q = """
                declare variable $a := 1
                declare function local:f($x as) {
                declare function local:g() { 2 };
                local:g()
                """;
        XqModule m = XqModule.parse(q);
        assertEquals(List.of("a"), m.decls(DeclKind.VARIABLE).stream().map(Decl::name).toList());
        assertEquals(List.of("local:f", "local:g"), m.decls(DeclKind.FUNCTION).stream().map(Decl::name).toList());
    }

    @Test
    void tokenAtCursor() {
        XqModule m = XqModule.parse("let  $abc := 1");
        assertEquals("$abc", m.tokenAt(6).text());
        assertEquals("$abc", m.tokenAt(9).text(), "end of the token being typed");
        assertNull(m.tokenAt(4));
    }
}
