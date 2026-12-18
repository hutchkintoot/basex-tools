package io.github.hutchkintoot.basex.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RunConfigTest {

    @TempDir
    Path dir;

    @Test
    void parsesCommentsTrailingCommasAndRelativePaths() throws Exception {
        Path f = dir.resolve(".basex-tools/config.json");
        Files.createDirectories(f.getParent());
        Files.writeString(f, """
                {
                  // the shared server
                  "server": { "port": 1985, "passwordEnv": "X_PW" },
                  "scenarios": [
                    { "name": "report", "query": "q/report.xq", "bind": { "n": 10, "f": 1.5, "s": "a", "b": true },
                      "context": "data/books.xml", "output": "out/report.xml" },
                  ],
                }
                """);
        Files.createDirectories(dir.resolve("q/sub"));
        RunConfig c = RunConfig.find(dir.resolve("q/sub"));
        assertNotNull(c);
        assertEquals("admin@localhost:1985", c.server.toString());
        RunConfig.Scenario s = c.scenario(dir.resolve("q/report.xq"), null);
        assertEquals("report", s.name());
        assertEquals(Map.of("n", 10L, "f", 1.5, "s", "a", "b", true), s.bind());
        assertEquals(dir.resolve("data/books.xml").toAbsolutePath().normalize(), s.context());
        assertEquals(dir.resolve("out/report.xml").toAbsolutePath().normalize(), s.output());
        assertSame(s, c.scenario(null, "report"));
        assertNull(c.scenario(dir.resolve("q/other.xq"), null));
    }

    @Test
    void noConfigAndBadConfig() throws Exception {
        assertNull(RunConfig.find(dir));
        Path f = dir.resolve(".basex-tools/config.json");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "{ \"scenarios\": [ { \"name\": \"x\" } ] }");
        var e = assertThrows(RunConfig.ConfigException.class, () -> RunConfig.find(dir));
        assertTrue(e.getMessage().contains("needs a name and a query"));
    }
}
