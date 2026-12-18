package io.github.hutchkintoot.basex.core;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which BaseX versions this build supports, and whether the one in use is among them.
 * basex-tools uses BaseX internals, so it is built and tested against one version
 * ({@code basex.version} in pom.xml) and promises to work from a floor ({@code basex.min.version}) up.
 * Outside that range it still runs, with a warning: see UPGRADING.md.
 */
public final class Compat {

    public enum Status { SUPPORTED, TOO_OLD, NEWER_THAN_TESTED }

    /** The oldest supported BaseX version and the one this build was tested against. */
    public static final String MIN;
    public static final String TESTED;

    static {
        Properties p = new Properties();
        try (InputStream in = Compat.class.getResourceAsStream("/io/github/hutchkintoot/basex/basex-tools.properties")) {
            if (in != null) p.load(in);
        } catch (Exception ignored) {
        }
        MIN = clean(p.getProperty("basex.min"));
        TESTED = clean(p.getProperty("basex.tested"));
    }

    private static String clean(String v) {
        return v == null || v.contains("${") ? null : v.trim();
    }

    private Compat() {
    }

    /** The version of the BaseX in use, such as "13.2" or "13.3 beta". */
    public static String basexVersion() {
        return org.basex.util.Prop.VERSION;
    }

    public static Status status() {
        return status(basexVersion(), MIN, TESTED);
    }

    static Status status(String version, String min, String tested) {
        if (min != null && compare(version, min) < 0) return Status.TOO_OLD;
        if (tested != null && compare(version, tested) > 0) return Status.NEWER_THAN_TESTED;
        return Status.SUPPORTED;
    }

    /** The status in words, for {@code basex-tools version}. */
    public static String describe() {
        return switch (status()) {
            case SUPPORTED -> "supported";
            case TOO_OLD -> "older than " + MIN + ": unsupported";
            case NEWER_THAN_TESTED -> "newer than tested " + TESTED;
        };
    }

    /** A warning for the user, or null if there is nothing to warn about. */
    public static String warning() {
        return switch (status()) {
            case SUPPORTED -> null;
            case TOO_OLD -> "BaseX " + basexVersion() + " is older than " + MIN
                    + ", the oldest version basex-tools supports. Some features may fail: please upgrade BaseX.";
            case NEWER_THAN_TESTED -> "BaseX " + basexVersion() + " is newer than " + TESTED
                    + ", the version this basex-tools was tested with. If something fails, please report it.";
        };
    }

    /**
     * Compares the numeric parts of two versions: "13.2" < "13.3 beta" = "13.3" < "14.0".
     * A missing part counts as 0, and anything after the numbers ("beta", "-SNAPSHOT") is ignored.
     */
    static int compare(String a, String b) {
        List<Integer> x = parts(a), y = parts(b);
        for (int i = 0; i < Math.max(x.size(), y.size()); i++) {
            int c = Integer.compare(i < x.size() ? x.get(i) : 0, i < y.size() ? y.get(i) : 0);
            if (c != 0) return c;
        }
        return 0;
    }

    private static List<Integer> parts(String v) {
        List<Integer> out = new ArrayList<>();
        if (v == null) return out;
        for (String p : v.trim().split("[^0-9.]", 2)[0].split("\\.")) {
            if (p.isEmpty()) break;
            try {
                out.add(Integer.parseInt(p));
            } catch (NumberFormatException e) {
                break;
            }
        }
        return out;
    }

    private static final Set<String> reported = ConcurrentHashMap.newKeySet();
    /** Where {@link #degraded} messages go besides stderr, such as the language client's log. */
    private static volatile java.util.function.Consumer<String> sink;

    public static void onDegraded(java.util.function.Consumer<String> to) {
        sink = to;
    }

    /**
     * Notes once that a feature is off because this BaseX does not have what it needs,
     * on stderr and to the {@link #onDegraded} sink.
     */
    public static void degraded(String feature, Throwable cause) {
        if (!reported.add(feature)) return;
        String msg = "basex-tools: " + feature + " is unavailable with BaseX " + basexVersion() + " (" + cause + ")";
        System.err.println(msg);
        var to = sink;
        if (to != null) to.accept(msg);
    }
}
