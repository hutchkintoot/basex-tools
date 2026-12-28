package io.github.hutchkintoot.basex.core;

import io.github.hutchkintoot.basex.core.XqLexer.Kind;
import io.github.hutchkintoot.basex.core.XqLexer.Token;
import org.basex.query.QueryContext;
import org.basex.query.expr.Expr;
import org.basex.query.func.Closure;
import org.basex.query.func.StaticFunc;
import org.basex.query.scope.AModule;
import org.basex.query.scope.MainModule;
import org.basex.query.scope.Scope;
import org.basex.query.util.ASTVisitor;
import org.basex.query.var.StaticVar;
import org.basex.query.var.Var;
import org.basex.query.var.VarRef;
import org.basex.util.InputInfo;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Which local variable binding each {@code $name} of a module refers to, as BaseX's parser
 * decided it: exact, including shadowing, closures and {@code group by}. Only available when
 * the module parses; otherwise {@link Scope} gives an approximation.
 *
 * <p>Global variables are not included: they are matched by expanded name.
 */
public final class VarLinks {

    /** Start offset of a VAR token → start offset of the binding's VAR token, for local variables. */
    private final Map<Integer, Integer> binding;

    private VarLinks(Map<Integer, Integer> binding) {
        this.binding = binding;
    }

    /** The binding a VAR token refers to (itself for a binding), or null if it is not a local variable. */
    public Integer bindingOf(Token var) {
        return binding.get(var.start());
    }

    /** All VAR tokens linked to the binding at the given offset. */
    public List<Integer> referencesOf(int bindingStart) {
        List<Integer> out = new ArrayList<>();
        for (var e : binding.entrySet()) if (e.getValue() == bindingStart) out.add(e.getKey());
        out.sort(null);
        return out;
    }

    public boolean isLocal(Token var) {
        return binding.containsKey(var.start());
    }

    /** Collects the variables of a module BaseX has just parsed (path: the module's file path). */
    static VarLinks collect(Workspace.Module m, QueryContext qc, AModule parsed, String path) {
        Collector c = new Collector();
        if (parsed instanceof MainModule mm && mm.expr != null) mm.expr.accept(c);
        for (StaticFunc f : functions(qc)) {
            if (samePath(f.info, path)) f.visit(c);
        }
        for (StaticVar v : qc.vars) {
            if (samePath(v.info, path)) v.visit(c);
        }
        return new VarLinks(c.resolve(m, path));
    }

    /**
     * The declared functions of a query: {@code QueryContext.funcs}, called {@code functions} before
     * BaseX 13.3. Looked up at run time, as one jar has to work with the user's BaseX, old or new.
     */
    private static final Field FUNCTIONS = functionsField();

    private static Field functionsField() {
        for (String name : new String[] {"funcs", "functions"}) {
            try {
                return QueryContext.class.getField(name);
            } catch (NoSuchFieldException e) {
                // the other name
            }
        }
        throw new IllegalStateException("This BaseX is not supported: QueryContext has no field for its functions");
    }

    @SuppressWarnings("unchecked")
    private static Iterable<StaticFunc> functions(QueryContext qc) {
        try {
            return (Iterable<StaticFunc>) FUNCTIONS.get(qc);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean samePath(InputInfo info, String path) {
        return info != null && Objects.equals(info.path(), path);
    }

    /** Gathers declarations and references by variable id, joining a closure's copies to the originals. */
    private static final class Collector extends ASTVisitor {
        final Map<Integer, Var> vars = new HashMap<>();
        final List<VarRef> refs = new ArrayList<>();
        /** Union-find over variable ids. */
        final Map<Integer, Integer> parent = new HashMap<>();

        int find(int id) {
            Integer p = parent.get(id);
            if (p == null || p == id) return id;
            int root = find(p);
            parent.put(id, root);
            return root;
        }

        void union(int a, int b) {
            int ra = find(a), rb = find(b);
            if (ra != rb) parent.put(Math.max(ra, rb), Math.min(ra, rb)); // the older variable wins
        }

        @Override
        public boolean variable(Var var) {
            vars.putIfAbsent(var.id, var);
            return true;
        }

        @Override
        public boolean used(VarRef ref) {
            refs.add(ref);
            vars.putIfAbsent(ref.var.id, ref.var);
            return true;
        }

        @Override
        public boolean subScope(Scope scope) {
            if (scope instanceof Closure cl) {
                // a captured variable is a copy inside the closure: it is the outer variable
                for (var it = cl.globalBindings(); it.hasNext(); ) {
                    Map.Entry<Var, Expr> e = it.next();
                    vars.putIfAbsent(e.getKey().id, e.getKey());
                    if (e.getValue() instanceof VarRef outer) {
                        vars.putIfAbsent(outer.var.id, outer.var);
                        union(e.getKey().id, outer.var.id);
                    }
                }
                return cl.visit(this);
            }
            return scope.visit(this);
        }

        Map<Integer, Integer> resolve(Workspace.Module m, String path) {
            // positions of declarations, per variable id; a reference at a declaration's position
            // (group by $k) makes the two the same variable
            Map<Integer, Integer> declAt = new HashMap<>();
            Map<Integer, Integer> idAtOffset = new HashMap<>();
            for (Var v : vars.values()) {
                Integer off = offset(m, v.info, path, v);
                if (off == null) continue;
                declAt.put(v.id, off);
                Integer other = idAtOffset.putIfAbsent(off, v.id);
                if (other != null) union(other, v.id);
            }
            for (VarRef r : refs) {
                Integer off = offset(m, r.info(), path, r.var);
                if (off == null) continue;
                Integer other = idAtOffset.get(off);
                if (other != null && declAt.containsKey(other) && declAt.get(other).equals(off) && other != r.var.id) union(other, r.var.id);
            }
            // the binding of each group: its earliest declaration in this file
            Map<Integer, Integer> rootDecl = new HashMap<>();
            for (var e : declAt.entrySet()) rootDecl.merge(find(e.getKey()), e.getValue(), Math::min);
            Map<Integer, Integer> out = new HashMap<>();
            for (var e : declAt.entrySet()) {
                Integer b = rootDecl.get(find(e.getKey()));
                if (b != null) out.put(e.getValue(), b);
            }
            for (VarRef r : refs) {
                Integer off = offset(m, r.info(), path, r.var);
                Integer b = rootDecl.get(find(r.var.id));
                if (off != null && b != null) out.putIfAbsent(off, b);
            }
            return out;
        }

        /** The offset of the VAR token BaseX's position points to, if it is that variable's name. */
        private static Integer offset(Workspace.Module m, InputInfo info, String path, Var v) {
            if (info == null || !Objects.equals(info.path(), path) || info.line() <= 0) return null;
            int off = m.lines.offsetOfCodePointColumn(info.line() - 1, Math.max(0, info.column() - 1));
            for (Token t : m.xq.code) {
                if (t.start() == off) {
                    if (t.kind() != Kind.VAR) return null;
                    String local = org.basex.util.Token.string(v.name.local());
                    String text = t.text();
                    return text.equals("$" + local) || text.endsWith(":" + local) || text.endsWith("}" + local) ? off : null;
                }
                if (t.start() > off) break;
            }
            return null;
        }
    }
}
