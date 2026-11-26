package org.tymz.metric;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Hand-computed expectations for StandardStaticMetrics. */
class StandardStaticMetricsTest {

    private final StandardStaticMetrics m = new StandardStaticMetrics();

    // Account: 2 instance fields (balance, owner), 1 static field (count).
    // Methods: deposit (uses balance, calls validate/1, log/1), withdraw (uses balance, calls validate/1),
    //          getOwner (uses owner), validate (uses none, static field only), plus 1 constructor.
    private static final String ACCOUNT = """
            package p;
            import java.util.List;
            public class Account {
                private static int count;
                private double balance;
                private String owner;
                public Account(String owner) { this.owner = owner; count++; }
                public void deposit(double x) {
                    if (validate(x)) { balance += x; }
                    log("deposit");
                }
                public void withdraw(double x) {
                    if (validate(x) && x <= balance) { balance -= x; } else { throw new IllegalStateException(); }
                }
                public String getOwner() { return owner; }
                private boolean validate(double x) { return x > 0 && count >= 0; }
                private void log(String s) { System.out.println(s); }
                class Inner { void inner() { if (true) { } } }
            }
            """;

    @Test
    void rfcCountsOwnOperationsPlusDistinctInvokedMethods() {
        StandardStaticMetrics.Result r = m.compute("p/Account.java", ACCOUNT);
        assertEquals("OK", r.status);
        // own operations: constructor, deposit, withdraw, getOwner, validate, log = 6
        // distinct invoked: validate/1, log/1, println/1 = 3
        assertEquals(9.0, r.values.get("RFC"));
    }

    @Test
    void lcomFollowsChidamberKemerer() {
        StandardStaticMetrics.Result r = m.compute("p/Account.java", ACCOUNT);
        // methods (constructors excluded): deposit{balance}, withdraw{balance}, getOwner{owner},
        // validate{}, log{} -> 10 pairs; sharing pairs Q = 1 (deposit,withdraw); P = 9 -> LCOM = 8
        assertEquals(8.0, r.values.get("LCOM"));
    }

    @Test
    void cycloSumIsMcCabeOverAllOperationsInTheFile() {
        StandardStaticMetrics.Result r = m.compute("p/Account.java", ACCOUNT);
        // ctor 1, deposit 2, withdraw 3 (if + &&), getOwner 1, validate 2 (&&), log 1, Inner.inner 2 = 12
        assertEquals(12.0, r.values.get("CYCLO_SUM"));
    }

    @Test
    void allSevenMetricsPresentForAParsableClass() {
        StandardStaticMetrics.Result r = m.compute("p/Account.java", ACCOUNT);
        for (String name : StandardStaticMetrics.NAMES) {
            assertTrue(r.values.containsKey(name), name);
        }
        assertTrue(r.values.get("CBO") >= 1.0);
    }

    @Test
    void mainTypeIsTheOneNamedLikeTheFile() {
        String src = "class Helper { void a(){} void b(){} void c(){} }\npublic class Main { void only(){} }";
        StandardStaticMetrics.Result r = m.compute("x/Main.java", src);
        assertEquals(1.0, r.values.get("RFC"));
    }

    @Test
    void unparsableFileYieldsNoValues() {
        StandardStaticMetrics.Result r = m.compute("x/Broken.java", "public class Broken { void a( { }");
        assertEquals("PARSE_ERROR", r.status);
        assertTrue(r.values.isEmpty());
    }

    @Test
    void fileWithoutTypeYieldsNoValues() {
        StandardStaticMetrics.Result r = m.compute("x/package-info.java", "package x;");
        assertEquals("NO_TYPE", r.status);
        assertFalse(r.values.containsKey("RFC"));
    }
}
