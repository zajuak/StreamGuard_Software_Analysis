package streamguard;

import com.sun.source.tree.*;
import com.sun.source.util.*;
import javax.lang.model.element.*;
import javax.lang.model.type.*;
import javax.lang.model.util.*;
import java.util.*;

/** A single javac symbol universe across all the supplied compilation units. */
final class Program extends TreePathScanner<Void, Void> {
    final Map<Tree, Element> symbols = new IdentityHashMap<>();
    final Map<Tree, CompilationUnitTree> files = new IdentityHashMap<>();
    final Map<Tree, String> owners = new IdentityHashMap<>();
    final List<MethodTree> methods = new ArrayList<>();
    final List<LambdaExpressionTree> lambdas = new ArrayList<>();
    final Map<Tree, TypeMirror> typesAt = new IdentityHashMap<>();
    final Types types;
    private final Elements elements;
    private final Trees trees;
    private final Map<Element, MethodTree> bodies = new HashMap<>();
    private final Map<Name, List<ExecutableElement>> byName = new HashMap<>();
    private final Map<Element, List<MethodTree>> dispatch = new HashMap<>();
    private CompilationUnitTree file;
    private String enclosing = "";

    Program(JavacTask task, Iterable<? extends CompilationUnitTree> units) {
        trees = Trees.instance(task);
        types = task.getTypes();
        elements = task.getElements();
        for (var unit : units) {
            file = unit;
            scan(unit, null);
        }
    }

    @Override public Void scan(Tree tree, Void unused) {
        if (tree != null) {
            files.put(tree, file);
            if (!enclosing.isEmpty()) owners.put(tree, enclosing);
        }
        return super.scan(tree, unused);
    }

    private Element bind(Tree tree) {
        var e = trees.getElement(getCurrentPath());
        if (e != null) symbols.put(tree, e);
        return e;
    }

    @Override public Void visitMethod(MethodTree t, Void unused) {
        String prev = enclosing;
        enclosing = t.getName().toString();
        if (bind(t) instanceof ExecutableElement method && t.getBody() != null) {
            methods.add(t);
            bodies.put(method, t);
            byName.computeIfAbsent(method.getSimpleName(), k -> new ArrayList<>()).add(method);
        }
        super.visitMethod(t, unused);
        enclosing = prev;
        return null;
    }

    @Override public Void visitLambdaExpression(LambdaExpressionTree t, Void unused) {
        lambdas.add(t);
        return super.visitLambdaExpression(t, unused);
    }

    @Override public Void visitMemberSelect(MemberSelectTree t, Void unused) {
        if (t.getIdentifier().contentEquals("MAX_VALUE") || t.getIdentifier().contentEquals("MIN_VALUE"))
            bind(t);
        return super.visitMemberSelect(t, unused);
    }

    @Override public Void visitIdentifier(IdentifierTree t, Void unused) {
        bind(t);
        return null;
    }

    @Override public Void visitVariable(VariableTree t, Void unused) {
        bind(t);
        return super.visitVariable(t, unused);
    }

    @Override public Void visitThrow(ThrowTree t, Void unused) {
        typesAt.put(t, trees.getTypeMirror(new TreePath(getCurrentPath(), t.getExpression())));
        return super.visitThrow(t, unused);
    }

    @Override public Void visitMethodInvocation(MethodInvocationTree t, Void unused) {
        bind(t);
        if (t.getMethodSelect() instanceof MemberSelectTree sel) {
            var path = new TreePath(getCurrentPath(), sel);
            typesAt.put(t, trees.getTypeMirror(new TreePath(path, sel.getExpression())));
        }
        return super.visitMethodInvocation(t, unused);
    }

    /** Direct binding or class hierarchy analysis over available source bodies. */
    List<MethodTree> targets(MethodInvocationTree call, Main.Config config) {
        if (!(symbols.get(call) instanceof ExecutableElement method)) return List.of();
        var selected = bodies.get(method);
        List<MethodTree> candidates;
        var mods = method.getModifiers();
        boolean direct = mods.contains(Modifier.STATIC) || mods.contains(Modifier.PRIVATE)
                || mods.contains(Modifier.FINAL) || method.getEnclosingElement().getModifiers().contains(Modifier.FINAL)
                || (call.getMethodSelect() instanceof MemberSelectTree m
                    && m.getExpression() instanceof IdentifierTree id && id.getName().contentEquals("super"));
        if (direct) candidates = selected == null ? List.of() : List.of(selected);
        else if (!config.cha) return List.of();
        else candidates = dispatch.computeIfAbsent(method, this::implementations);
        if (candidates.isEmpty()) return candidates;
        TypeMirror receiver = typesAt.get(call);
        List<MethodTree> out = new ArrayList<>();
        for (var candidate : candidates) {
            if (!config.cross && files.get(call) != files.get(candidate)) continue;
            var element = symbols.get(candidate);
            if (receiver != null && !direct && receiver.getKind() == TypeKind.DECLARED && element != method) {
                var type = types.erasure(element.getEnclosingElement().asType());
                if (!types.isSubtype(type, types.erasure(receiver))
                        && !types.isSubtype(types.erasure(receiver), type)) continue;
            }
            out.add(candidate);
        }
        return out;
    }

    private List<MethodTree> implementations(Element e) {
        var method = (ExecutableElement) e;
        List<MethodTree> out = new ArrayList<>();
        for (var impl : byName.getOrDefault(method.getSimpleName(), List.of())) {
            if (impl.equals(method) || (impl.getEnclosingElement() instanceof TypeElement type
                    && elements.overrides(impl, method, type))) out.add(bodies.get(impl));
        }
        return out;
    }

    boolean catches(TypeMirror thrown, CatchTree handler) {
        Element e = symbols.get(handler.getParameter());
        if (e == null || thrown == null || thrown.getKind() == TypeKind.ERROR) return false;
        if (e.asType() instanceof UnionType multi)
            return multi.getAlternatives().stream().anyMatch(t -> types.isAssignable(thrown, t));
        return types.isAssignable(thrown, e.asType());
    }
}
