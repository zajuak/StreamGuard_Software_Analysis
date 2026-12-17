package streamguard;

import com.sun.source.tree.*;
import javax.lang.model.element.*;
import java.util.*;

import static streamguard.Report.Rule.*;
import static streamguard.State.*;

/** Transfer functions for expressions. Only Java Stream APIs change a stage's typestate. */
final class Protocol {
    private static final Set<String> TYPES = Set.of("java.util.stream.Stream", "java.util.stream.BaseStream",
            "java.util.stream.IntStream", "java.util.stream.LongStream", "java.util.stream.DoubleStream");
    private static final Set<String> FILE_APIS = Set.of("lines", "walk", "list", "find");
    private static final Set<String> IDENTITY = Set.of("parallel", "sequential", "onClose", "unordered");
    private final Map<Tree, Element> symbols;
    private final Report report;
    private final Main.Config config;

    Protocol(Map<Tree, Element> symbols, Report report, Main.Config config) {
        this.config = config;
        this.symbols = symbols;
        this.report = report;
    }

    static boolean streamType(Element symbol) {
        if (symbol == null) return false;
        var type = symbol instanceof ExecutableElement m ? m.getReturnType() : symbol.asType();
        return type instanceof javax.lang.model.type.DeclaredType d
                && d.asElement() instanceof TypeElement t && TYPES.contains(t.getQualifiedName().toString());
    }

    private static String owner(ExecutableElement m) {
        return m.getEnclosingElement() instanceof TypeElement type ? type.getQualifiedName().toString() : "";
    }

    boolean modeled(MethodInvocationTree call) {
        return fileSource(call) || (symbols.get(call) instanceof ExecutableElement m && TYPES.contains(owner(m)));
    }

    boolean fileSource(MethodInvocationTree call) {
        return symbols.get(call) instanceof ExecutableElement m && owner(m).equals("java.nio.file.Files")
                && FILE_APIS.contains(m.getSimpleName().toString());
    }

    static Element local(Element e) {
        if (e == null) return null;
        return switch (e.getKind()) {
            case LOCAL_VARIABLE, PARAMETER, RESOURCE_VARIABLE, EXCEPTION_PARAMETER -> e;
            default -> null;
        };
    }

    void assign(State s, Tree target, Stage value) {
        Element var = local(symbols.get(target));
        if (var == null) {
            s.escape(value); // field / array store
            return;
        }
        s.guards.remove(var);
        if (value == null) s.locals.remove(var);
        else s.locals.put(var, value);
    }

    Stage invoke(State s, MethodInvocationTree call, Stage receiver, List<Stage> args) {
        Element symbol = symbols.get(call);
        if (fileSource(call)) return s.create(call, true);
        if (symbol instanceof ExecutableElement m && TYPES.contains(owner(m))
                && m.getModifiers().contains(Modifier.STATIC) && m.getSimpleName().contentEquals("concat")) {
            List<Pipeline> inputs = new ArrayList<>();
            for (var arg : args) if (arg != null) {
                if (available(s, arg, call, "concat")) s.used.put(arg, call);
                inputs.add(arg.pipeline);
            }
            return new Stage(new Pipeline(call, false, inputs, s.trace.size()));
        }
        if (symbol instanceof ExecutableElement m && TYPES.contains(owner(m)) && receiver != null
                && !m.getModifiers().contains(Modifier.STATIC)) {
            String name = m.getSimpleName().toString();
            if (name.equals("close")) {
                s.close(receiver, call);
                return null;
            }
            if (name.equals("isParallel")) return null;
            Pipeline p = receiver.pipeline;
            if (!available(s, receiver, call, name)) return null;
            if (IDENTITY.contains(name)) return receiver;
            s.used.put(receiver, call);
            s.note(report.at(call, name + "()"));
            return streamType(m) ? new Stage(p) : null;
        }
        // Unknown callees may take ownership. A stream-valued result is treated as borrowed.
        if (!config.borrow) args.forEach(s::escape);
        return streamType(symbol) ? s.create(call, false) : null;
    }

    private boolean available(State s, Stage stage, Tree call, String name) {
        Pipeline p = stage.pipeline;
        Tree close = s.closed.get(p);
        Tree use = s.used.get(stage);
        if (close == null && use == null) return true;
        var path = s.evidence(report, p, close != null
                ? report.at(close, "已关闭") : report.at(use, "已使用"));
        path.add(report.at(call, name + "()"));
        report.warn(call, close != null ? SG003 : SG002, path);
        return false;
    }

    void checkReturn(State s, boolean outer) {
        if (s.returned != null) {
            Stage v = s.returned;
            Tree invalid = s.closed.getOrDefault(v.pipeline, s.used.get(v));
            if (invalid != null) {
                var path = s.evidence(report, v.pipeline, report.at(invalid, "流已失效"));
                path.add(report.at(s.end, "返回"));
                report.warn(s.end, SG004, path);
            } else if (outer) s.escape(v);
        }
    }

    void finish(State s) {
        checkReturn(s, true);
        for (Pipeline p : s.pending.keySet()) {
            var exit = s.end == null ? Report.Step.text("到达方法末尾") : report.at(s.end, s.exit.name());
            report.warn(s.pending.get(p), SG001, s.evidence(report, p, exit));
        }
    }
}
