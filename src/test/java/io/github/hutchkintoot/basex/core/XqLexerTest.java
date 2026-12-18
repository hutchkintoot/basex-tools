package io.github.hutchkintoot.basex.core;

import io.github.hutchkintoot.basex.core.XqLexer.Kind;
import io.github.hutchkintoot.basex.core.XqLexer.Token;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class XqLexerTest {

    static List<String> texts(String q, Kind kind) {
        return XqLexer.tokenize(q).stream().filter(t -> t.kind() == kind).map(Token::text).toList();
    }

    @Test
    void namesVariablesAndOperators() {
        List<Token> ts = XqLexer.tokenize("let $a-b := fn:count(Q{urn:x}f(), p:*, *:local) return child::x[. != 1]");
        assertEquals(List.of("let", "fn:count", "Q{urn:x}f", "p:*", "*:local", "return", "child", "x"),
                ts.stream().filter(t -> t.kind() == Kind.NAME).map(Token::text).toList());
        assertEquals(List.of("$a-b"), texts("let $a-b := 1", Kind.VAR));
        assertTrue(texts("child::x", Kind.PUNCT).contains("::"));
        assertEquals(List.of(":="), texts("let $a:=1", Kind.PUNCT));
        assertEquals(List.of("$a"), texts("let $a:=1", Kind.VAR));
    }

    @Test
    void nestedCommentsAndStrings() {
        List<Token> ts = XqLexer.tokenize("(: a (: nested :) still :) 'it''s' \"say \"\"hi\"\"\" 1.5e3 .5");
        assertEquals(Kind.COMMENT, ts.get(0).kind());
        assertEquals("(: a (: nested :) still :)", ts.get(0).text());
        assertEquals("it's", ts.get(1).value());
        assertEquals("say \"hi\"", ts.get(2).value());
        assertEquals(List.of("1.5e3", ".5"), ts.subList(3, 5).stream().map(Token::text).toList());
    }

    @Test
    void directConstructorsSkipTextButLexEnclosedExpressions() {
        String q = "<a href=\"{$u}\" x='if a &lt; b'>text with $notAVar and 'quotes' {$v}<b>{ $w }</b><!-- $c --></a>";
        assertEquals(List.of("$u", "$v", "$w"), texts(q, Kind.VAR));
        assertEquals(List.of("a", "b", "b", "a"), texts(q, Kind.XML_TAG));
        assertEquals(List.of("href", "x"), texts(q, Kind.XML_ATTR));
        assertTrue(texts(q, Kind.STRING).isEmpty(), "text content is not a string literal");
        assertEquals(List.of("if a &lt; b", "text with $notAVar and 'quotes' "), texts(q, Kind.XML_TEXT));
    }

    @Test
    void lessThanIsAComparisonAfterAnOperand() {
        assertEquals(List.of("$a", "$b"), texts("$a <$b", Kind.VAR));
        assertTrue(texts("$a <b", Kind.XML_TAG).isEmpty());
        assertTrue(texts("count(x) <b", Kind.XML_TAG).isEmpty());
        assertEquals(List.of("b", "b"), texts("return <b>{1}</b>", Kind.XML_TAG));
        assertEquals(List.of("b"), texts("(1, <b/>)", Kind.XML_TAG));
    }

    @Test
    void stringTemplatesAndConstructors() {
        assertEquals(List.of("$name"), texts("`Hello {$name}, {{literal}} ``tick```", Kind.VAR));
        assertEquals(List.of("$x"), texts("``[ a `{ $x }` b $no ]``", Kind.VAR));
        List<Token> ts = XqLexer.tokenize("``[ a `{ $x }` b ]`` , 1");
        assertEquals(",", ts.get(ts.size() - 2).text(), ts.toString());
    }

    @Test
    void unterminatedInputDoesNotFail() {
        for (String q : List.of("'abc", "(: open", "<a b=\"{ $x", "<a>{ $x ", "``[ `{ ", "`a {", "Q{urn")) {
            assertNotNull(XqLexer.tokenize(q), q);
        }
        assertEquals(List.of("$x"), texts("<a>{ $x ", Kind.VAR));
    }
}
