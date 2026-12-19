package io.github.hutchkintoot.basex.core;

import org.basex.BaseXServer;
import org.basex.core.Context;
import org.basex.core.cmd.AlterPassword;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RunnerTest {

    @TempDir
    Path dir;
    Context ctx;
    ByteArrayOutputStream log = new ByteArrayOutputStream();
    Runner runner;

    @BeforeEach
    void setUp() throws Exception {
        ctx = new Context();
        runner = new Runner(ctx, new PrintStream(log, true, StandardCharsets.UTF_8));
        Files.createDirectories(dir.resolve("lib"));
        Files.writeString(dir.resolve("lib/m.xqm"), """
                module namespace m = "urn:m";
                declare function m:twice($x) { $x * 2 };
                declare function m:fail() { error(xs:QName("m:oops"), "failed in lib") };
                """);
        Files.writeString(dir.resolve("main.xq"), """
                xquery version "3.1";
                import module namespace m = "urn:m" at "lib/m.xqm";
                declare variable $n as xs:integer external := 1;
                <r n="{ m:twice($n) }" b="{ count(.//b) }" doc="{ count(doc('d.xml')//b) }"/>
                """);
        Files.writeString(dir.resolve("d.xml"), "<a><b/><b/><b/></a>");
        Files.writeString(dir.resolve("err.xq"), "import module namespace m = \"urn:m\" at \"lib/m.xqm\";\nlet $x := 1\nreturn m:fail()\n");
        Files.writeString(dir.resolve("static.xq"), "xquery version '3.1';  let $x := 1\nreturn $y\n");
    }

    @AfterEach
    void tearDown() {
        ctx.close();
    }

    String run(String file, Map<String, Object> bind, String context, RunConfig.Server server) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        runner.run(new Runner.Request(dir.resolve(file), bind, context == null ? null : dir.resolve(context), null), server, out);
        return out.toString(StandardCharsets.UTF_8);
    }

    void checkRuns(RunConfig.Server server) throws Exception {
        assertEquals("<r n=\"42\" b=\"3\" doc=\"3\"/>", run("main.xq", Map.of("n", server == null ? "21" : 21L), "d.xml", server));

        var e = assertThrows(Runner.RunException.class, () -> run("err.xq", Map.of(), null, server));
        assertEquals(dir.resolve("lib/m.xqm") + ":3:34", e.failure.path() + ":" + e.failure.line() + ":" + e.failure.column());
        assertTrue(e.failure.code().endsWith("oops"), e.failure.code());

        e = assertThrows(Runner.RunException.class, () -> run("static.xq", Map.of(), null, server));
        assertEquals(dir.resolve("static.xq") + ":2:8: error [XPST0008] Undeclared variable: $y.", e.getMessage().replace("err:XPST", "XPST"));

        // Query text: the path need not exist, but imports and doc() resolve against it.
        assertEquals("<r n=\"6\" doc=\"3\"/>", runText("""
                import module namespace m = "urn:m" at "lib/m.xqm";
                <r n="{ m:twice(3) }" doc="{ count(doc('d.xml')//b) }"/>""", server));
        e = assertThrows(Runner.RunException.class, () -> runText("let $x := 1\nreturn $y", server));
        assertEquals(dir.resolve("selection.xq") + ":2:8", e.failure.path() + ":" + e.failure.line() + ":" + e.failure.column());
    }

    String runText(String text, RunConfig.Server server) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        runner.run(new Runner.Request(dir.resolve("selection.xq"), text, Map.of(), null, null), server, out);
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void inProcess() throws Exception {
        checkRuns(null);
        Path out = dir.resolve("out/r.xml");
        runner.run(new Runner.Request(dir.resolve("main.xq"), Map.of(), dir.resolve("d.xml"), out), null, OutputStream.nullOutputStream());
        assertEquals("<r n=\"2\" b=\"3\" doc=\"3\"/>", Files.readString(out));
    }

    @Test
    void onAServer() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        Context serverCtx = new Context();
        new AlterPassword("admin", "test-pw").execute(serverCtx);
        BaseXServer server = new BaseXServer(serverCtx, "-p" + port, "-z");
        try {
            checkRuns(new RunConfig.Server("localhost", port, "admin", "test-pw", null));
            var e = assertThrows(java.io.IOException.class, () -> run("main.xq", Map.of(), null, new RunConfig.Server("localhost", port, "admin", "wrong", null)));
            assertTrue(e.getMessage().contains("cannot connect"), e.getMessage());
        } finally {
            server.stop();
        }
    }

    @Test
    void baseUriGoesAfterTheVersionDeclaration() {
        Path f = Path.of("/q/x.xq");
        Runner.Injected q = Runner.withBaseUri("xquery version '3.1';  $y", f);
        assertEquals("xquery version '3.1'; declare base-uri \"file:///q/x.xq\";  $y", q.text());
        Runner.Failure fl = Runner.serverFailure("Stopped at ., 1/" + (24 + q.length()) + ":\n[XPST0008] Undeclared variable: $y.", f, q);
        assertEquals(24, fl.column());
        assertEquals("declare base-uri \"file:///q/x.xq\";1", Runner.withBaseUri("1", f).text());
        assertEquals("declare base-uri 'x:/'; 1", Runner.withBaseUri("declare base-uri 'x:/'; 1", f).text());
    }
}
