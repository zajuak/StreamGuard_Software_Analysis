package streamguard;

import com.sun.source.tree.*;
import com.sun.source.util.TreeScanner;
import javax.lang.model.element.*;
import java.util.*;
import java.util.function.*;

import static streamguard.State.*;
import static streamguard.State.Exit.*;

/** Structured control flow. Each transfer returns the disjunction of its successors. */
final class Flow {
    private static final int PATHS = 128, LOOP_LIMIT = 256, CALL_DEPTH = 8;
    private final Map<Tree, Element> symbols;
    private final Program program;
    private final Set<MethodTree> stack = new HashSet<>();
    private final Main.Stats stats;
    private final Main.Config config;
    private final Report report;
    private final Protocol protocol;
    private int budget;
    private boolean truncated, unsupported;

    Flow(Program program, Report report,
         Main.Stats stats, Main.Config config) {
        this.program = program;
        symbols = program.symbols;
        this.report = report;
        this.stats = stats;
        this.config = config;
        protocol = new Protocol(symbols, report, config);
    }

    void analyze(MethodTree method) {
        analyze(method, method.getName().toString(), method.getParameters(), method.getBody());
    }

    void analyze(LambdaExpressionTree lambda) {
        analyze(null, report.at(lambda, "lambda").toString(), lambda.getParameters(), lambda.getBody());
    }

    private void analyze(MethodTree method, String name, List<? extends VariableTree> params, Tree body) {
        State start = new State();
        for (var param : params) {
            if (Protocol.streamType(symbols.get(param))) protocol.assign(start, param, start.create(param, false));
        }
        int before = stats.sources;
        var scan = new TreeScanner<Void, Void>() {
            boolean stream;
            @Override public Void visitMethodInvocation(MethodInvocationTree call, Void v) {
                if (protocol.fileSource(call)) stats.sources++;
                if (Protocol.streamType(symbols.get(call))) stream = true;
                return super.visitMethodInvocation(call, v);
            }
            @Override public Void visitClass(ClassTree t, Void v) { return null; }
            @Override public Void visitLambdaExpression(LambdaExpressionTree t, Void v) { return null; }
        };
        scan.scan(body, null);
        if (start.locals.isEmpty() && !scan.stream && stats.sources == before) return;
        stats.methods++;
        truncated = unsupported = false;
        budget = 20000;
        report.method = name;
        if (method != null) stack.add(method);
        if (body instanceof BlockTree block) {
            step(start, block).forEach(protocol::finish);
        } else {
            eval(start, body, (s, v) -> {
                s.stop(RETURN, body, v);
                return List.of(s);
            }).forEach(protocol::finish);
        }
        if (method != null) stack.remove(method);
        if (truncated) stats.truncated++;
        if (unsupported) stats.unsupported++;
    }

    private <T, R> List<R> flat(List<? extends T> items, Function<T, List<R>> f) {
        List<R> out = new ArrayList<>();
        for (T item : items) {
            if (budget <= 0 || out.size() >= PATHS) {
                truncated = true;
                break;
            }
            for (R result : f.apply(item)) {
                if (out.size() == PATHS) {
                    truncated = true;
                    break;
                }
                out.add(result);
            }
        }
        return out;
    }

    private List<State> block(List<State> states, List<? extends StatementTree> statements) {
        for (var stmt : statements) {
            states = flat(states, s -> step(s, stmt));
        }
        return states;
    }

    private List<State> step(State s, StatementTree t) {
        if (s.exit != NEXT || t == null) return List.of(s);
        if (--budget < 0) { truncated = true; return List.of(); }
        if (t instanceof BlockTree b) return block(List.of(s), b.getStatements());
        if (t instanceof VariableTree v) {
            return eval(s, v.getInitializer(), (a, val) -> {
                bind(a, v, v.getInitializer(), val);
                return List.of(a);
            });
        }
        if (t instanceof ExpressionStatementTree e) return eval(s, e.getExpression(), Flow::discard);
        if (t instanceof IfTree i) {
            return branch(s, i.getCondition(), (a, yes) -> step(a, yes ? i.getThenStatement() : i.getElseStatement()));
        }
        if (t instanceof ReturnTree r) return eval(s, r.getExpression(), (a, v) -> {
            a.stop(RETURN, t, v);
            return List.of(a);
        });
        if (t instanceof ThrowTree th) return eval(s, th.getExpression(), (a, v) -> {
            a.stop(THROW, t, null);
            a.thrown = program.typesAt.get(t);
            return List.of(a);
        });
        if (t instanceof SwitchTree sw)
            return select(s, sw.getExpression(), sw.getCases(), null);
        if (t instanceof YieldTree yield) return eval(s, yield.getValue(), (a, v) -> {
            a.stop(YIELD, t, v);
            return List.of(a);
        });
        if (t instanceof TryTree tr) return attempt(s, tr);
        if (t instanceof WhileLoopTree w) return loop(s, w.getCondition(), w.getStatement(), List.of(), false, false);
        if (t instanceof DoWhileLoopTree w) return loop(s, w.getCondition(), w.getStatement(), List.of(), true, false);
        if (t instanceof ForLoopTree f) {
            return flat(block(List.of(s), f.getInitializer()),
                    a -> loop(a, f.getCondition(), f.getStatement(), f.getUpdate(), false, false));
        }
        if (t instanceof EnhancedForLoopTree f) {
            return eval(s, f.getExpression(), (a, v) -> loop(a, f.getExpression(), f.getStatement(), List.of(), false, true));
        }
        if (t instanceof BreakTree b && b.getLabel() == null) s.stop(BREAK, t, null);
        else if (t instanceof ContinueTree c && c.getLabel() == null) s.stop(CONTINUE, t, null);
        else if (t instanceof SynchronizedTree sync) return step(s, sync.getBlock());
        else if (!(t instanceof EmptyStatementTree || t instanceof ClassTree)) {
            unsupported = true;
            return List.of();
        }
        return List.of(s);
    }

    private record BackEdge(State state, int round) {}

    private List<State> loop(State s, ExpressionTree cond, StatementTree body,
                             List<? extends StatementTree> update, boolean first, boolean enhanced) {
        LoopHead head = new LoopHead(s);
        Deque<BackEdge> todo = new ArrayDeque<>();
        todo.add(new BackEdge(s, 0));
        List<State> exits = new ArrayList<>();
        int visits = 0;
        while (!todo.isEmpty()) {
            if (++visits > LOOP_LIMIT || exits.size() >= PATHS || budget <= 0) {
                truncated = true;
                break;
            }
            var edge = todo.removeFirst();
            State current = edge.state();
            boolean mandatory = first && edge.round() == 0;
            if (!config.bounded && !mandatory && !head.admit(current, stats)) continue;
            Decision next = (a, enter) -> {
                if (!enter) return List.of(a);
                if (config.bounded && edge.round() >= 2) { truncated = true; return List.of(); }
                return flat(step(a, body), b -> {
                    if (b.exit == BREAK) {
                        b.stop(NEXT, null, null);
                        return List.of(b);
                    }
                    if (b.exit == CONTINUE) b.stop(NEXT, null, null);
                    if (b.exit != NEXT) return List.of(b);
                    var advanced = block(List.of(b), update);
                    List<State> ended = new ArrayList<>();
                    for (var c : advanced) {
                        if (c.exit != NEXT) ended.add(c);
                        else if (todo.size() < LOOP_LIMIT) todo.addLast(new BackEdge(c, edge.round() + 1));
                        else truncated = true;
                    }
                    return ended;
                });
            };
            if (mandatory || cond == null) exits.addAll(next.apply(current, true));
            else if (enhanced) {
                exits.add(current.copy());
                exits.addAll(next.apply(current, true));
            } else exits.addAll(branch(current, cond, next));
        }
        return exits;
    }

    /** Each possible case is an entry, not an independent if. The selector runs once. */
    private List<State> select(State s, ExpressionTree selector, List<? extends CaseTree> cases, Result next) {
        return eval(s, selector, (a, ignored) -> {
            List<Integer> entries = new ArrayList<>();
            List<Integer> constants = new ArrayList<>();
            int fallback = -1;
            var term = config.numeric ? a.numbers.read(selector, a, symbols) : null;
            Integer known = a.numbers.exact(term);
            boolean matched = false;
            for (int i = 0; i < cases.size(); i++) {
                var labels = cases.get(i).getExpressions();
                if (labels.isEmpty()) { fallback = i; continue; }
                boolean possible = false;
                for (var label : labels) {
                    Integer k = a.numbers.exact(a.numbers.read(label, a, symbols));
                    if (k != null) constants.add(k);
                    if (known == null || k == null || known.equals(k)) possible = true;
                    if (known != null && known.equals(k)) matched = true;
                }
                if (possible) entries.add(i);
            }
            if (!matched && (fallback >= 0 || next == null)) entries.add(fallback);
            return flat(entries, i -> {
                State fork = a.copy();
                if (i < 0) return List.of(fork);
                CaseTree arm = cases.get(i);
                var labels = arm.getExpressions();
                if (term != null && labels.size() == 1) {
                    var key = fork.numbers.read(labels.get(0), fork, symbols);
                    if (key != null && !fork.numbers.assume(Tree.Kind.EQUAL_TO, term, key, true)) return List.of();
                } else if (term != null && labels.isEmpty()) {
                    for (int k : constants)
                        if (!fork.numbers.assume(Tree.Kind.NOT_EQUAL_TO, term, new Bounds.Term(null, k), true))
                            return List.of();
                }
                fork.note(report.at(arm, labels.isEmpty() ? "default" : "case " + labels));
                List<State> outcomes;
                if (arm.getCaseKind() == CaseTree.CaseKind.RULE) {
                    if (arm.getBody() instanceof ExpressionTree expr)
                        return eval(fork, expr, next == null ? Flow::discard : next);
                    outcomes = step(fork, (StatementTree) arm.getBody());
                } else {
                    outcomes = List.of(fork);
                    for (int j = i; j < cases.size(); ++j) outcomes = block(outcomes, cases.get(j).getStatements());
                }
                return flat(outcomes, result -> {
                    if (next != null && result.exit == YIELD) {
                        Stage value = result.returned;
                        result.stop(NEXT, null, null);
                        return next.apply(result, value);
                    }
                    if (next == null && result.exit == BREAK) result.stop(NEXT, null, null);
                    return List.of(result);
                });
            });
        });
    }

    private List<State> attempt(State s, TryTree t) {
        List<State> after = resources(s, t, 0);
        if (!t.getCatches().isEmpty()) {
            after = flat(after, a -> {
                if (a.exit != THROW) return List.of(a);
                for (var c : t.getCatches()) {
                    if (!program.catches(a.thrown, c)) continue;
                    a.stop(NEXT, null, null);
                    a.thrown = null;
                    a.note(report.at(c, "进入 catch"));
                    return step(a, c.getBlock());
                }
                return List.of(a);
            });
        }
        if (t.getFinallyBlock() == null) return after;
        return flat(after, a -> {
            Exit exit = a.exit;
            var thrown = a.thrown;
            Tree end = a.end;
            Stage value = a.returned;
            a.stop(NEXT, null, null);
            var results = step(a, t.getFinallyBlock());
            for (var result : results) if (result.exit == NEXT) {
                result.stop(exit, end, value);
                result.thrown = thrown;
            }
            return results;
        });
    }

    private List<State> resources(State s, TryTree t, int i) {
        if (i == t.getResources().size()) return step(s, t.getBlock());
        Tree r = t.getResources().get(i);
        Tree init = r instanceof VariableTree v ? v.getInitializer() : r;
        return eval(s, init, (a, val) -> {
            if (r instanceof VariableTree) protocol.assign(a, r, val);
            var results = resources(a, t, i + 1);
            for (var result : results) result.close(val, r);
            return results;
        });
    }

    @FunctionalInterface private interface Decision { List<State> apply(State s, boolean yes); }
    @FunctionalInterface private interface Result { List<State> apply(State s, Stage value); }

    private static List<State> discard(State s, Stage ignored) { return List.of(s); }

    private List<State> branch(State s, ExpressionTree test, Decision next) {
        if (test instanceof ParenthesizedTree p) return branch(s, p.getExpression(), next);
        if (test instanceof LiteralTree l && l.getValue() instanceof Boolean b) return next.apply(s, b);
        if (test instanceof UnaryTree u && test.getKind() == Tree.Kind.LOGICAL_COMPLEMENT)
            return branch(s, u.getExpression(), (a, yes) -> next.apply(a, !yes));
        if (test instanceof BinaryTree b && shortCircuit(b)) {
            boolean and = b.getKind() == Tree.Kind.CONDITIONAL_AND;
            return branch(s, b.getLeftOperand(), (a, yes) ->
                    yes == and ? branch(a, b.getRightOperand(), next) : next.apply(a, yes));
        }
        if (config.numeric && test instanceof BinaryTree op) {
            var left = s.numbers.read(op.getLeftOperand(), s, symbols);
            var right = s.numbers.read(op.getRightOperand(), s, symbols);
            if (left != null && right != null) {
                return flat(List.of(true, false), yes -> {
                    State fork = s.copy();
                    if (!fork.numbers.assume(test.getKind(), left, right, yes)) {
                        stats.pruned++;
                        return List.of();
                    }
                    fork.note(report.at(test, test + " = " + yes));
                    return next.apply(fork, yes);
                });
            }
        }
        Element guard = config.guards && test instanceof IdentifierTree ? Protocol.local(symbols.get(test)) : null;
        if (guard != null && s.guards.containsKey(guard)) return next.apply(s, s.guards.get(guard));
        return eval(s, test, (a, v) -> flat(List.of(true, false), yes -> {
            State fork = a.copy();
            if (guard != null) fork.guards.put(guard, yes);
            fork.note(report.at(test, "条件=" + yes));
            return next.apply(fork, yes);
        }));
    }

    private static boolean shortCircuit(BinaryTree b) {
        return b.getKind() == Tree.Kind.CONDITIONAL_AND || b.getKind() == Tree.Kind.CONDITIONAL_OR;
    }

    private void bind(State s, Tree lhs, Tree rhs, Stage value) {
        if (rhs instanceof IdentifierTree && value != null) {
            if (!config.alias) value = s.create(value.pipeline.source, false);
            else s.note(report.at(rhs, "别名赋值"));
        }
        protocol.assign(s, lhs, value);
        Element target = Protocol.local(symbols.get(lhs));
        if (config.numeric) s.numbers.assign(target, s.numbers.read(rhs, s, symbols));
        if (config.guards && target != null && rhs instanceof LiteralTree l && l.getValue() instanceof Boolean b)
            s.guards.put(target, b);
    }

    /** Continuations retain the expression context when a subexpression forks. */
    private List<State> eval(State s, Tree tree, Result next) {
        if (--budget < 0) { truncated = true; return List.of(); }
        if (tree == null || tree instanceof LambdaExpressionTree) return next.apply(s, null);
        if (tree instanceof IdentifierTree) return next.apply(s, s.locals.get(symbols.get(tree)));
        if (tree instanceof ParenthesizedTree p) return eval(s, p.getExpression(), next);
        if (tree instanceof TypeCastTree c) return eval(s, c.getExpression(), next);
        if (tree instanceof AssignmentTree a) {
            return eval(s, a.getExpression(), (b, v) -> {
                bind(b, a.getVariable(), a.getExpression(), v);
                return next.apply(b, v);
            });
        }
        if (tree instanceof ConditionalExpressionTree c) return branch(s, c.getCondition(),
                (a, yes) -> eval(a, yes ? c.getTrueExpression() : c.getFalseExpression(), next));
        if (tree instanceof MethodInvocationTree call) {
            Tree receiver = call.getMethodSelect() instanceof MemberSelectTree m ? m.getExpression() : null;
            return eval(s, receiver, (a, r) -> arguments(a, call.getArguments(), new ArrayList<>(),
                    (b, args) -> invoke(b, call, r, args, next)));
        }
        if (tree instanceof NewClassTree c) {
            return arguments(s, c.getArguments(), new ArrayList<>(), (a, args) -> {
                args.forEach(a::escape);
                return next.apply(a, null);
            });
        }
        Result drop = (a, v) -> next.apply(a, null);
        if (tree instanceof BinaryTree b) {
            if (shortCircuit(b)) return branch(s, b, (a, yes) -> next.apply(a, null));
            return eval(s, b.getLeftOperand(), (a, v) -> eval(a, b.getRightOperand(), drop));
        }
        if (tree instanceof UnaryTree u) {
            Element target = Protocol.local(symbols.get(u.getExpression()));
            switch (tree.getKind()) {
                case PREFIX_INCREMENT, POSTFIX_INCREMENT -> s.numbers.shift(target, 1);
                case PREFIX_DECREMENT, POSTFIX_DECREMENT -> s.numbers.shift(target, -1);
                default -> { }
            }
            return eval(s, u.getExpression(), drop);
        }
        if (tree instanceof CompoundAssignmentTree c) {
            var var = Protocol.local(symbols.get(c.getVariable()));
            s.guards.remove(var);
            Integer delta = s.numbers.exact(s.numbers.read(c.getExpression(), s, symbols));
            if (delta != null && c.getKind() == Tree.Kind.PLUS_ASSIGNMENT) s.numbers.shift(var, delta);
            else if (delta != null && c.getKind() == Tree.Kind.MINUS_ASSIGNMENT) s.numbers.shift(var, -(long) delta);
            else s.numbers.forget(var);
            return eval(s, c.getExpression(), drop);
        }
        if (tree instanceof MemberSelectTree m) return eval(s, m.getExpression(), drop);
        if (tree instanceof ArrayAccessTree a) {
            var values = s.arrays.get(symbols.get(a.getExpression()));
            if (values != null) {
                Integer i = s.numbers.exact(s.numbers.read(a.getIndex(), s, symbols));
                if (i != null && i >= 0 && i < values.size()) return next.apply(s, values.get(i));
                return flat(values, v -> next.apply(s.copy(), v));
            }
            return eval(s, a.getExpression(), (b, v) -> eval(b, a.getIndex(), drop));
        }
        if (tree instanceof InstanceOfTree i) return eval(s, i.getExpression(), drop);
        if (tree instanceof SwitchExpressionTree sw)
            return select(s, sw.getExpression(), sw.getCases(), next);
        return next.apply(s, null);
    }

    @FunctionalInterface private interface Arguments { List<State> apply(State s, List<Stage> args); }

    private List<State> arguments(State s, List<? extends ExpressionTree> exprs, List<Stage> args, Arguments next) {
        if (args.size() == exprs.size()) return next.apply(s, args);
        return eval(s, exprs.get(args.size()), (a, v) -> {
            var more = new ArrayList<>(args);
            more.add(v);
            return arguments(a, exprs, more, next);
        });
    }

    private List<State> invoke(State s, MethodInvocationTree call, Stage receiver, List<Stage> args, Result next) {
        Element symbol = symbols.get(call);
        boolean relevant = Protocol.streamType(symbol) || args.stream().anyMatch(Objects::nonNull);
        if (config.calls && relevant && !protocol.modeled(call)) {
            var targets = program.targets(call, config);
            if (!targets.isEmpty()) {
                return flat(targets, target -> {
                    State frame = targets.size() == 1 ? s : s.copy();
                    var method = (ExecutableElement) symbols.get(target);
                    if (stack.size() >= CALL_DEPTH || stack.contains(target)) {
                        truncated = true;
                        return next.apply(frame, protocol.invoke(frame, call, receiver, args));
                    }
                    if (program.files.get(call) != program.files.get(target)) stats.crossCalls++;
                    if (!method.getModifiers().contains(Modifier.STATIC)) stats.virtualCalls++;
                    return inline(frame, call, target, args, next);
                });
            }
        }
        List<State> exceptional = new ArrayList<>();
        if (config.exceptions && symbol instanceof ExecutableElement unresolved && !s.pending.isEmpty()) {
            for (var type : unresolved.getThrownTypes()) {
                var alt = s.copy();
                alt.stop(THROW, call, null);
                alt.thrown = type;
                alt.note(report.at(call, "可能抛出 " + type));
                exceptional.add(alt);
                stats.exceptions++;
            }
        }
        var normal = next.apply(s, protocol.invoke(s, call, receiver, args));
        if (exceptional.isEmpty()) return normal;
        exceptional.addAll(normal);
        return exceptional;
    }

    private List<State> inline(State caller, MethodInvocationTree call, MethodTree target,
                               List<Stage> args, Result next) {
        State frame = caller.copy();
        frame.locals.clear();
        frame.guards.clear();
        frame.arrays.clear();
        frame.numbers = new Bounds();
        var method = (ExecutableElement) symbols.get(target);
        frame.note(report.at(call, "调用 " + method.getEnclosingElement().getSimpleName() + "." + target.getName()));
        for (int i = 0; i < target.getParameters().size(); i++) {
            var param = target.getParameters().get(i);
            if (method.isVarArgs() && i == target.getParameters().size() - 1) {
                frame.arrays.put(symbols.get(param), new ArrayList<>(args.subList(i, args.size())));
                break;
            }
            var actual = call.getArguments().get(i);
            if (config.numeric) {
                Integer value = caller.numbers.exact(caller.numbers.read(actual, caller, symbols));
                if (value != null) frame.numbers.assign(symbols.get(param), new Bounds.Term(null, value));
            }
            protocol.assign(frame, param, args.get(i));
            Boolean fact = actual instanceof LiteralTree l && l.getValue() instanceof Boolean b
                    ? b : caller.guards.get(symbols.get(actual));
            if (config.guards && fact != null) frame.guards.put(symbols.get(param), fact);
        }
        String previous = report.method;
        report.method = target.getName().toString();
        stack.add(target);
        var results = step(frame, target.getBody());
        for (State result : results) protocol.checkReturn(result, false);
        stack.remove(target);
        report.method = previous;
        return flat(results, a -> {
            a.arrays.clear();
            a.arrays.putAll(caller.arrays);
            a.numbers = caller.numbers.copy();
            a.locals.clear();
            a.locals.putAll(caller.locals);
            a.guards.clear();
            a.guards.putAll(caller.guards);
            if (a.exit == THROW) return List.of(a);
            Stage value = a.returned;
            // A factory transfers the obligation to the specific call, not to every caller.
            if (value != null && a.pending.containsKey(value.pipeline)
                    && !caller.pending.containsKey(value.pipeline)) a.pending.put(value.pipeline, call);
            a.stop(NEXT, null, null);
            return next.apply(a, value);
        });
    }
}
