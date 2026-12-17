import java.util.stream.IntStream;

/** Small executable counterexamples. Kept separate from the development regression set. */
public final class Boundaries {
    static void square(int x) {
        if (x < -2 || x > 2) return;
        var s = IntStream.of(1);
        s.count();
        if (x * x < 0) s.sum();
    }

    static void capture() {
        var s = IntStream.of(1);
        Runnable consume = () -> { s.count(); };
        consume.run();
        s.sum();
    }

    static void direct() {
        var s = IntStream.of(1);
        s.count();
        s.sum();
    }

    static void check(String name, Runnable run) {
        try {
            run.run();
            System.out.println(name + " completed");
        } catch (IllegalStateException expected) {
            System.out.println(name + " IllegalStateException");
        }
    }

    public static void main(String[] args) {
        for (int i = -2; i <= 2; i++) {
            int x = i;
            check("square(" + x + ")", () -> square(x));
        }
        check("capture", Boundaries::capture);
        check("direct", Boundaries::direct);
    }
}
