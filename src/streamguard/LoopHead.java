package streamguard;

import com.sun.source.tree.Tree;
import javax.lang.model.element.Element;
import java.util.*;
import static streamguard.State.*;

/**
 * Loop-head antichain. Renaming local stage identities prevents a fresh, properly
 * closed stream on each iteration from keeping an otherwise stable loop alive.
 */
final class LoopHead {
    private static final int DELAY = 6;
    private record Pipe(Tree origin, boolean closed, Tree obligation, List<Integer> inputs) {}
    private record Ref(int stage, int pipeline, boolean used) {}
    private record Shape(Map<Element, Boolean> guards, Map<Element, Ref> variables,
                         List<Ref> roots, Map<Integer, Pipe> pipes, Set<Tree> outstanding) {}

    private final List<Stage> roots = new ArrayList<>();
    private final Map<Shape, List<Bounds>> heads = new HashMap<>();

    LoopHead(State entry) {
        roots.addAll(entry.locals.values());
        for (var array : entry.arrays.values()) roots.addAll(array);
    }

    private static final class Encoder {
        final State state;
        final Map<Stage, Integer> ids = new IdentityHashMap<>();
        final Map<Pipeline, Integer> pipeIds = new IdentityHashMap<>();
        final Map<Integer, Pipe> pipes = new HashMap<>();

        private final Set<Pipeline> visible = new HashSet<>();

        Encoder(State state, List<Stage> roots) {
            this.state = state;
            visible.addAll(state.pending.keySet());
            for (var ref : roots) if (ref != null) visible.add(ref.pipeline);
            for (var ref : state.locals.values()) visible.add(ref.pipeline);
        }

        // A hidden intermediate concat node matters only through its reachable inputs.
        private void collect(Pipeline input, List<Integer> inputs, Set<Pipeline> seen) {
            if (!seen.add(input)) return;
            if (visible.contains(input)) inputs.add(pipe(input));
            else for (var p : input.inputs) collect(p, inputs, seen);
        }

        int pipe(Pipeline p) {
            Integer old = pipeIds.get(p);
            if (old != null) return old;
            int id = pipeIds.size();
            pipeIds.put(p, id);
            List<Integer> inputs = new ArrayList<>();
            Set<Pipeline> seen = new HashSet<>();
            for (var input : p.inputs) collect(input, inputs, seen);
            pipes.put(id, new Pipe(p.source, state.closed.containsKey(p), state.pending.get(p), inputs));
            return id;
        }

        Ref ref(Stage v) {
            if (v == null) return new Ref(-1, -1, false);
            return new Ref(ids.computeIfAbsent(v, k -> ids.size()), pipe(v.pipeline), state.used.containsKey(v));
        }
    }

    boolean admit(State s, Main.Stats stats) {
        stats.loops++;
        Encoder encoder = new Encoder(s, roots);
        var pinned = roots.stream().map(encoder::ref).toList();
        Map<Element, Ref> variables = new HashMap<>();
        s.locals.forEach((var, stage) -> variables.put(var, encoder.ref(stage)));
        Shape shape = new Shape(Map.copyOf(s.guards), variables, pinned, encoder.pipes,
                Set.copyOf(s.pending.values()));
        List<Bounds> prior = heads.computeIfAbsent(shape, k -> new ArrayList<>());
        for (Bounds past : prior) if (past.covers(s.numbers)) {
            stats.joins++;
            return false;
        }
        prior.removeIf(s.numbers::covers);
        if (prior.size() >= DELAY) {
            Bounds larger = prior.get(0);
            for (int i = 1; i < prior.size(); ++i) larger = larger.widen(prior.get(i));
            s.numbers = larger.widen(s.numbers);
            prior.clear();
            s.note(Report.Step.text("循环数值约束已放宽"));
            stats.widened++;
        }
        prior.add(s.numbers.copy());
        return true;
    }
}
