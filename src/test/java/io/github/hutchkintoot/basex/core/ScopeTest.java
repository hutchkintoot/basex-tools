package io.github.hutchkintoot.basex.core;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ScopeTest {

    /** The local variables in scope at the '|' in the text. */
    static List<String> at(String textWithCursor) {
        int offset = textWithCursor.indexOf('|');
        Workspace ws = new Workspace();
        URI uri = URI.create("file:///tmp/scope-test.xq");
        ws.setOpen(uri, textWithCursor.replace("|", ""));
        return Scope.at(ws.module(uri), offset).stream().map(b -> b.var().text()).toList();
    }

    @Test
    void flworClauses() {
        assertEquals(List.of("$x", "$i", "$y", "$n"), at("for $x at $i in 1 to 3 let $y := $x, $n := 2 return |"));
        assertEquals(List.of("$x"), at("for $x in 1 to 3 where | return $x"));
        assertEquals(List.of(), at("for |"), "the variable being bound");
    }

    @Test
    void scopeEndsWithTheEnclosingBrackets() {
        assertEquals(List.of(), at("(for $x in 1 return $x), |"));
        assertEquals(List.of("$a"), at("let $a := 1 return (let $b := 2 return $b, |)").subList(0, 1));
        assertEquals(List.of("$a"), at("let $a := 1 return ((let $b := 2 return $b), |)"));
    }

    @Test
    void parametersAndInlineFunctions() {
        assertEquals(List.of("$a", "$b"), at("declare function local:f($a as xs:int, $b) { | };\n1"));
        assertEquals(List.of(), at("declare function local:f($a) { 1 };\n|"));
        assertEquals(List.of("$y"), at("let $f := function($y) { | } return 1").subList(1, 2));
        assertEquals(List.of(), at("local:f($a, |)"), "arguments are not parameters");
    }

    @Test
    void quantifiersTypeswitchAndCopy() {
        assertEquals(List.of("$x"), at("some $x in (1, 2) satisfies |"));
        assertEquals(List.of("$s"), at("typeswitch (1) case $s as xs:string return | default return 0"));
        assertEquals(List.of("$c"), at("copy $c := <a/> modify | return $c"));
    }

    @Test
    void localsDoNotLeakIntoOtherDeclarations() {
        assertEquals(List.of(), at("declare function local:f() { let $a := 1 return $a };\ndeclare function local:g() { | };\n1"));
    }
}
