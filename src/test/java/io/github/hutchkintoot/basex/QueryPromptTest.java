package io.github.hutchkintoot.basex;

import org.basex.core.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class QueryPromptTest {

    static final String NS = """
            <article xmlns="http://docbook.org/ns/docbook" xmlns:xl="http://www.w3.org/1999/xlink"><title>T å</title>\
            <link xl:href="x"/><p:i xmlns:p="urn:first"/><p:i xmlns:p="urn:second"/></article>""";

    @TempDir
    Path dir;
    ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();

    boolean ask(QueryPrompt.Input in) throws Exception {
        out.reset();
        err.reset();
        Context ctx = new Context();
        try {
            return new QueryPrompt(dir.resolve("d.xml"), ctx, in, new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(err, true, StandardCharsets.UTF_8)).loop();
        } finally {
            ctx.close();
        }
    }

    boolean ask(String... lines) throws Exception {
        return ask(QueryPrompt.lines(new BufferedReader(new StringReader(String.join("\n", lines))), null));
    }

    String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    String err() {
        return err.toString(StandardCharsets.UTF_8);
    }

    @Test
    void namespacesOfTheDocument() throws Exception {
        Files.writeString(dir.resolve("d.xml"), NS);
        assertTrue(ask("//title/string()", "//@xl:href/string()", "count(//p:i)", "namespace-uri(//p:i)", "<a><b/></a>"), err());
        assertEquals("T å\nx\n1\nurn:first\n<a><b/></a>\n", out().replace("\r", ""));
        assertEquals("1 item\n".repeat(5), err());
    }

    @Test
    void declarationsInTheQueryWin() throws Exception {
        Files.writeString(dir.resolve("d.xml"), NS);
        Files.writeString(dir.resolve("m.xqm"), "module namespace xl = 'urn:m'; declare function xl:f() { 7 };");
        assertTrue(ask("declare namespace p = 'urn:second'; namespace-uri(//p:i)",
                "declare default element namespace ''; count(//title)",
                "import module namespace xl = 'urn:m' at 'm.xqm'; xl:f()"), err());
        assertEquals("urn:second\n0\n7\n", out());
    }

    @Test
    void errorsDoNotEndIt() throws Exception {
        Files.writeString(dir.resolve("d.xml"), "<a><b/></a>");
        assertFalse(ask("//b[", ":nope", "", "count(//b)", ":quit", "2"));
        assertEquals("1\n", out());
        assertTrue(err().contains("XPST0003") && err().contains("(line 1, column "), err());
        assertTrue(err().contains("unknown command :nope"), err());
    }

    @Test
    void oneItemPerLine() throws Exception {
        Files.writeString(dir.resolve("d.xml"), "<a><b/><c/></a>");
        assertTrue(ask("/a/*", "1 to 2"), err());
        assertEquals("<b/>\n<c/>\n1\n2\n", out());
        assertEquals("2 items\n2 items\n", err());
    }

    @Test
    void linesContinueAfterABackslash() throws Exception {
        Files.writeString(dir.resolve("d.xml"), "<a><b/></a>");
        assertTrue(ask("for $b in //b \\", "return \\", "name($b)"), err());
        assertEquals("b\n", out());
    }

    @Test
    void readsTheDocumentAgainForEveryQuery() throws Exception {
        Path f = dir.resolve("d.xml");
        Files.writeString(f, "<a><b/></a>");
        String[] versions = {"<a><b/><b/></a>", "<a>\n<b></a>", "<a/>"};
        int[] asked = {0};
        assertFalse(ask(prompt -> {
            if (asked[0] > 0 && asked[0] <= versions.length) Files.writeString(f, versions[asked[0] - 1]);
            return asked[0]++ <= versions.length ? "count(//b)" : null;
        }));
        assertEquals("1\n2\n0\n", out());
        assertTrue(err().contains(f + ":2: error not well-formed XML"), err());
    }

    @Test
    void updatesLeaveTheFileAlone() throws Exception {
        Path f = dir.resolve("d.xml");
        Files.writeString(f, "<a><b/></a>");
        assertTrue(ask("delete node //b", "count(//b)"), err());
        assertEquals("1\n", out());
        assertEquals("<a><b/></a>", Files.readString(f));
    }

    @Test
    void resultFilesAndEditors() throws Exception {
        for (var e : Map.of("<a/><b/>", ".xml", "12", ".txt").entrySet()) {
            Path f = QueryPrompt.writeResult(e.getKey().getBytes(StandardCharsets.UTF_8));
            assertTrue(f.toString().endsWith(e.getValue()), f.toString());
            assertEquals(e.getKey(), Files.readString(f));
            Files.delete(f);
        }
        assertEquals(List.of("zed", "--existing", "/r.xml"), QueryPrompt.editorCommands(Map.of("ZED_TERM", "true"), "/r.xml").get(0));
        assertEquals(List.of(), QueryPrompt.editorCommands(Map.of(), "/r.xml"));
    }
}
