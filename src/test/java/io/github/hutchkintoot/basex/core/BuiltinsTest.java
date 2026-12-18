package io.github.hutchkintoot.basex.core;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuiltinsTest {

    static final Path UNDOCUMENTED = Path.of("src/test/resources/undocumented-functions.txt");

    /**
     * Every built-in function has a documentation link, or is listed as undocumented. A new BaseX
     * version that adds functions fails here: rerun scripts/gen-doc-links.py (see UPGRADING.md),
     * and list what docs.basex.org still lacks.
     */
    @Test
    void everyFunctionHasADocLink() throws IOException {
        Set<String> listed = Files.readAllLines(UNDOCUMENTED).stream().map(String::strip)
                .filter(l -> !l.isEmpty() && !l.startsWith("#")).collect(Collectors.toCollection(TreeSet::new));
        Set<String> missing = new TreeSet<>(), linked = new TreeSet<>();
        for (Builtins.Fn f : Builtins.get().all()) {
            String key = (f.prefix().isEmpty() ? "fn" : f.prefix()) + ":" + f.name().local();
            if (f.docUrl() == null) missing.add(key);
            else linked.add(key);
        }
        Set<String> unexpected = new TreeSet<>(missing);
        unexpected.removeAll(listed);
        assertEquals(Set.of(), unexpected, "built-in functions without a doc link: rerun scripts/gen-doc-links.py,"
                + " or add them to " + UNDOCUMENTED);
        Set<String> stale = new TreeSet<>(listed);
        stale.retainAll(linked);
        assertEquals(Set.of(), stale, "listed in " + UNDOCUMENTED + " but documented now: remove them");
    }

    @Test
    void readsTheFunctionsOfBaseX() {
        assertTrue(Builtins.get().size() > 500, "fn, map, array and the BaseX modules");
    }
}
