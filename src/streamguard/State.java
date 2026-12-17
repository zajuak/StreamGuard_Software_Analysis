package streamguard;

import com.sun.source.tree.Tree;
import javax.lang.model.element.Element;
import java.util.*;
import streamguard.Report.Step;
import javax.lang.model.type.TypeMirror;

/** One abstract path. Identity distinguishes two evaluations of the same allocation site. */
final class State {
    static final class Pipeline {
        final Tree source;
        final boolean owned;
        final List<Pipeline> inputs;
        final int createdAt;
        Pipeline(Tree source, boolean owned, List<Pipeline> inputs, int createdAt) {
            this.createdAt = createdAt;
            this.source = source;
            this.owned = owned;
            this.inputs = List.copyOf(inputs);
        }
    }

    static final class Stage {
        final Pipeline pipeline;
        Stage(Pipeline pipeline) { this.pipeline = pipeline; }
    }

    enum Exit { NEXT, RETURN, THROW, BREAK, CONTINUE, YIELD }

    final Map<Element, Stage> locals = new HashMap<>();
    final Map<Element, Boolean> guards = new HashMap<>();
    final Map<Pipeline, Tree> pending = new LinkedHashMap<>();
    final Map<Stage, Tree> used = new HashMap<>();
    final Map<Pipeline, Tree> closed = new HashMap<>();
    final List<Step> trace = new ArrayList<>();
    final Map<Element, List<Stage>> arrays = new HashMap<>();
    Bounds numbers = new Bounds();
    TypeMirror thrown;
    Exit exit = Exit.NEXT;
    Tree end;
    Stage returned;

    State copy() {
        State s = new State();
        s.locals.putAll(locals);
        s.numbers = numbers.copy();
        s.arrays.putAll(arrays);
        s.thrown = thrown;
        s.guards.putAll(guards);
        s.pending.putAll(pending);
        s.used.putAll(used);
        s.closed.putAll(closed);
        s.trace.addAll(trace);
        s.exit = exit;
        s.end = end;
        s.returned = returned;
        return s;
    }

    Stage create(Tree site, boolean owned) {
        Pipeline p = new Pipeline(site, owned, List.of(), trace.size());
        if (owned) pending.put(p, site);
        return new Stage(p);
    }

    void close(Stage stage, Tree at) {
        if (stage != null) close(stage.pipeline, at);
    }

    private void close(Pipeline p, Tree at) {
        if (closed.putIfAbsent(p, at) != null) return;
        pending.remove(p);
        p.inputs.forEach(input -> close(input, at));
    }

    void escape(Stage stage) {
        if (stage != null) escape(stage.pipeline);
    }

    private void escape(Pipeline p) {
        pending.remove(p);
        p.inputs.forEach(this::escape);
    }

    void stop(Exit kind, Tree site, Stage result) {
        exit = kind;
        end = site;
        returned = result;
    }

    void note(Step event) {
        if (trace.size() < 16) trace.add(event);
        else if (trace.size() == 16) trace.add(Step.text("…"));
    }

    List<Step> evidence(Report report, Pipeline pipeline, Step last) {
        var path = new ArrayList<>(trace);
        path.add(pipeline.createdAt, report.at(pipeline.source, pipeline.owned ? "打开文件流" : "流来源"));
        path.add(last);
        return path;
    }
}
