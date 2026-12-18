package io.github.hutchkintoot.basex;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Entry point. BaseX is not part of the runnable jar: when it is not already on the class path,
 * this finds the user's BaseX installation ({@link BaseXHome}), loads it together with this jar in
 * a new class loader and runs {@link Cli} there. That way queries are checked by the same BaseX,
 * with the same options, repository and databases, that the user runs them with.
 *
 * <p>This class must not refer to BaseX classes.
 */
public final class Main {

    public static void main(String[] argv) throws Exception {
        if (onClassPath("org.basex.core.Context")) {
            Cli.main(argv);
            return;
        }
        Path home;
        try {
            home = BaseXHome.find();
        } catch (IllegalStateException e) {
            System.err.println("basex-tools: " + e.getMessage());
            System.exit(2);
            return;
        }
        List<URL> urls = new ArrayList<>();
        urls.add(Main.class.getProtectionDomain().getCodeSource().getLocation());
        for (Path jar : BaseXHome.classPath(home)) urls.add(jar.toUri().toURL());
        ClassLoader loader = new URLClassLoader("basex-tools", urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
        Thread.currentThread().setContextClassLoader(loader);
        try {
            loader.loadClass("io.github.hutchkintoot.basex.Cli").getMethod("main", String[].class).invoke(null, (Object) argv);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause() instanceof Exception x ? x : e;
        }
    }

    private static boolean onClassPath(String name) {
        try {
            Class.forName(name, false, Main.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /** Locates a BaseX installation. */
    public static final class BaseXHome {
        private BaseXHome() {
        }

        /**
         * The first of, in this order: the {@code basex.home} system property, {@code $BASEX_HOME}, the
         * installation the {@code basex} command on the PATH belongs to, and a few usual places.
         * Each may name the installation folder or its BaseX.jar.
         */
        public static Path find() {
            List<String> tried = new ArrayList<>();
            for (String explicit : new String[] {System.getProperty("basex.home"), System.getenv("BASEX_HOME")}) {
                if (explicit == null || explicit.isBlank()) continue;
                Path p = Path.of(explicit).toAbsolutePath();
                if (coreJar(p) != null) return p;
                throw new IllegalStateException("no BaseX.jar in " + p + " (from basex.home / BASEX_HOME)");
            }
            Path fromPath = fromCommand();
            if (fromPath != null) return fromPath;
            tried.add("the basex command on the PATH");
            String user = System.getProperty("user.home");
            for (String c : new String[] {user + "/.local/opt/basex", user + "/basex", user + "/BaseX", "/opt/basex",
                    "/usr/local/basex", "/usr/share/basex", "/usr/share/java/basex", "/Applications/BaseX.app/Contents/Java",
                    "C:\\Program Files\\BaseX", "C:\\Program Files (x86)\\BaseX"}) {
                Path p = Path.of(c);
                if (coreJar(p) != null) return p;
                tried.add(c);
            }
            throw new IllegalStateException("cannot find a BaseX installation. Set BASEX_HOME to its folder"
                    + " (the one holding BaseX.jar). Tried: " + String.join(", ", tried));
        }

        /** The folder of the {@code basex} script on the PATH, following symlinks: its parent holds BaseX.jar. */
        static Path fromCommand() {
            String path = System.getenv("PATH");
            if (path == null) return null;
            for (String dir : path.split(java.io.File.pathSeparator)) {
                if (dir.isEmpty()) continue;
                for (String exe : new String[] {"basex", "basex.bat"}) {
                    Path f = Path.of(dir, exe);
                    if (!Files.isRegularFile(f)) continue;
                    try {
                        Path real = f.toRealPath();
                        Path home = real.getParent() == null ? null : real.getParent().getParent();
                        if (home != null && coreJar(home) != null) return home;
                    } catch (IOException | RuntimeException ignored) {
                    }
                }
            }
            return null;
        }

        /** BaseX's own jar in the folder (or the path itself, if it is that jar), or null. */
        static Path coreJar(Path p) {
            if (Files.isRegularFile(p) && p.getFileName().toString().toLowerCase().endsWith(".jar")) return p;
            if (!Files.isDirectory(p)) return null;
            for (String n : new String[] {"BaseX.jar", "basex.jar"}) {
                if (Files.isRegularFile(p.resolve(n))) return p.resolve(n);
            }
            try (Stream<Path> s = Files.list(p)) {
                return s.filter(f -> f.getFileName().toString().matches("(?i)basex-\\d[\\w.-]*\\.jar")).findFirst().orElse(null);
            } catch (IOException e) {
                return null;
            }
        }

        /** BaseX.jar and the jars in lib/ and lib/custom/, as the basex script puts them on its class path. */
        public static List<Path> classPath(Path home) {
            List<Path> out = new ArrayList<>();
            Path core = coreJar(home);
            if (core == null) return out;
            out.add(core);
            Path dir = Files.isDirectory(home) ? home : home.getParent();
            for (String sub : new String[] {"lib/custom", "lib"}) {
                Path d = dir.resolve(sub);
                if (!Files.isDirectory(d)) continue;
                try (Stream<Path> s = Files.list(d)) {
                    s.filter(f -> f.getFileName().toString().endsWith(".jar")).sorted().forEach(out::add);
                } catch (IOException ignored) {
                }
            }
            return out;
        }
    }
}
