package io.github.hutchkintoot.basex.core;

import org.junit.jupiter.api.Test;

import static io.github.hutchkintoot.basex.core.Compat.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class CompatTest {

    @Test
    void compareVersions() {
        assertEquals(0, Compat.compare("13.2", "13.2"));
        assertEquals(0, Compat.compare("13.3 beta", "13.3"));
        assertEquals(0, Compat.compare("13.3-SNAPSHOT", "13.3"));
        assertEquals(0, Compat.compare("13", "13.0"));
        assertTrue(Compat.compare("13.2", "13.10") < 0, "numeric, not text");
        assertTrue(Compat.compare("14.0", "13.2") > 0);
        assertTrue(Compat.compare("13.2.1", "13.2") > 0);
    }

    @Test
    void status() {
        assertEquals(TOO_OLD, Compat.status("13.0", "13.1", "13.2"));
        assertEquals(SUPPORTED, Compat.status("13.1", "13.1", "13.2"));
        assertEquals(SUPPORTED, Compat.status("13.2", "13.1", "13.2"));
        assertEquals(NEWER_THAN_TESTED, Compat.status("13.3 beta", "13.1", "13.2"));
        assertEquals(NEWER_THAN_TESTED, Compat.status("14.0", "13.1", "13.2"));
        assertEquals(SUPPORTED, Compat.status("9.0", null, null), "no range known: say nothing");
    }

    @Test
    void theBuildRecordsItsRange() {
        assertNotNull(Compat.MIN, "basex-tools.properties is filtered by Maven");
        assertNotNull(Compat.TESTED);
        assertEquals(SUPPORTED, Compat.status(), "the tests run on a supported BaseX");
    }
}
