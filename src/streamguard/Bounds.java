package streamguard;

import com.sun.source.tree.*;
import javax.lang.model.element.Element;
import javax.lang.model.type.TypeKind;
import java.util.*;

import static com.sun.source.tree.Tree.Kind.*;

/**
 * A closed difference-bound matrix over Java int locals and a distinguished
 * zero (null). An absent arc means no information. A negative cycle is bottom.
 * All arithmetic below uses long; only proven non-wrapping expressions are affine.
 */
final class Bounds {
    private static final long INF = 1L << 50;
    private static final long MIN = Integer.MIN_VALUE, MAX = Integer.MAX_VALUE;
    private record Edge(Element x, Element y) {}
    record Term(Element variable, long offset) {}
    private final Map<Edge, Long> upper = new HashMap<>();

    Bounds copy() {
        Bounds b = new Bounds();
        b.upper.putAll(upper);
        return b;
    }

    private long bound(Element x, Element y) {
        if (Objects.equals(x, y)) return 0;
        return upper.getOrDefault(new Edge(x, y), y == null ? MAX : x == null ? -MIN : INF);
    }

    private Set<Element> variables() {
        Set<Element> vars = new HashSet<>();
        vars.add(null);
        for (Edge e : upper.keySet()) {
            vars.add(e.x);
            vars.add(e.y);
        }
        return vars;
    }

    /** Insert x-y <= k. Every newly shortened path crosses this edge once. */
    private boolean constrain(Element x, Element y, long k) {
        if (k >= bound(x, y)) return true;
        if (bound(y, x) < -k) return false;
        Set<Element> vars = variables();
        vars.add(x);
        vars.add(y);
        for (var i : vars) {
            long left = bound(i, x);
            if (left == INF) continue;
            for (var j : vars) {
                long right = bound(y, j);
                if (right == INF) continue;
                long d = left + k + right;
                if (d < bound(i, j)) upper.put(new Edge(i, j), d);
            }
        }
        return true;
    }

    private boolean le(Term a, Term b, int delta) {
        return constrain(a.variable, b.variable, b.offset - a.offset + delta);
    }

    private boolean fits(Element x, long offset) {
        return -bound(null, x) + offset >= MIN && bound(x, null) + offset <= MAX;
    }

    Term read(Tree tree, State s, Map<Tree, Element> symbols) {
        if (tree instanceof ParenthesizedTree p) return read(p.getExpression(), s, symbols);
        if (tree instanceof LiteralTree l && l.getValue() instanceof Integer i) return new Term(null, i);
        if (tree instanceof IdentifierTree) {
            Element var = Protocol.local(symbols.get(tree));
            if (var != null && var.asType().getKind() == TypeKind.INT) return new Term(var, 0);
            if (symbols.get(tree) instanceof javax.lang.model.element.VariableElement e
                    && e.getConstantValue() instanceof Integer i) return new Term(null, i);
        }
        if (tree instanceof MemberSelectTree && symbols.get(tree) instanceof javax.lang.model.element.VariableElement c
                && c.getConstantValue() instanceof Integer value) return new Term(null, value);
        if (tree instanceof MemberSelectTree m && m.getIdentifier().contentEquals("length")) {
            var array = s.arrays.get(symbols.get(m.getExpression()));
            if (array != null) return new Term(null, array.size());
        }
        if (tree instanceof BinaryTree op && (tree.getKind() == PLUS || tree.getKind() == MINUS)) {
            Term a = read(op.getLeftOperand(), s, symbols), b = read(op.getRightOperand(), s, symbols);
            if (a == null || b == null) return null;
            if (b.variable != null && a.variable == null && tree.getKind() == PLUS) {
                Term temp = a;
                a = b;
                b = temp;
            }
            if (b.variable == null) {
                long d = a.offset + (tree.getKind() == PLUS ? b.offset : -b.offset);
                if (fits(a.variable, d)) return new Term(a.variable, d);
            }
        }
        return null;
    }

    Integer exact(Term t) {
        if (t == null || bound(t.variable, null) != -bound(null, t.variable)) return null;
        return (int) (bound(t.variable, null) + t.offset);
    }

    void forget(Element var) {
        if (var != null) upper.keySet().removeIf(e -> var.equals(e.x) || var.equals(e.y));
    }

    void assign(Element var, Term value) {
        if (var == null || var.asType().getKind() != TypeKind.INT) return;
        if (value != null && var.equals(value.variable)) {
            shift(var, value.offset);
            return;
        }
        forget(var);
        if (value != null) {
            constrain(var, value.variable, value.offset);
            constrain(value.variable, var, -value.offset);
        }
    }

    void shift(Element var, long amount) {
        if (var == null || var.asType().getKind() != TypeKind.INT) return;
        if (!fits(var, amount)) { forget(var); return; }
        long hi = bound(var, null) + amount;
        long lo = bound(null, var) - amount;
        upper.replaceAll((e, val) -> var.equals(e.x) ? val + amount : var.equals(e.y) ? val - amount : val);
        upper.put(new Edge(var, null), hi);
        upper.put(new Edge(null, var), lo);
    }

    boolean assume(Tree.Kind op, Term a, Term b, boolean yes) {
        if (!yes) op = switch (op) {
            case LESS_THAN -> GREATER_THAN_EQUAL;
            case LESS_THAN_EQUAL -> GREATER_THAN;
            case GREATER_THAN -> LESS_THAN_EQUAL;
            case GREATER_THAN_EQUAL -> LESS_THAN;
            case EQUAL_TO -> NOT_EQUAL_TO;
            case NOT_EQUAL_TO -> EQUAL_TO;
            default -> op;
        };
        return switch (op) {
            case LESS_THAN -> le(a, b, -1);
            case LESS_THAN_EQUAL -> le(a, b, 0);
            case GREATER_THAN -> le(b, a, -1);
            case GREATER_THAN_EQUAL -> le(b, a, 0);
            case EQUAL_TO -> le(a, b, 0) && le(b, a, 0);
            case NOT_EQUAL_TO -> {
                // A disjunction is outside one DBM. Refine it when the ordering is known.
                if (bound(a.variable, b.variable) <= b.offset - a.offset) yield le(a, b, -1);
                if (bound(b.variable, a.variable) <= a.offset - b.offset) yield le(b, a, -1);
                yield true;
            }
            default -> true;
        };
    }

    boolean covers(Bounds other) {
        for (var e : upper.entrySet()) {
            Edge k = e.getKey();
            if (other.bound(k.x, k.y) > e.getValue()) return false;
        }
        return true;
    }

    /** Retain only stable constraints, and reclose the resulting graph. */
    Bounds widen(Bounds other) {
        Bounds out = new Bounds();
        for (var e : upper.entrySet()) {
            Edge k = e.getKey();
            if (other.bound(k.x, k.y) <= e.getValue()) out.constrain(k.x, k.y, e.getValue());
        }
        return out;
    }
}
