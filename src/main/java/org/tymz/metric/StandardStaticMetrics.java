package org.tymz.metric;

import net.sourceforge.pmd.lang.LanguageProcessor;
import net.sourceforge.pmd.lang.LanguageProcessorRegistry;
import net.sourceforge.pmd.lang.ast.Parser;
import net.sourceforge.pmd.lang.ast.SemanticErrorReporter;
import net.sourceforge.pmd.lang.document.FileId;
import net.sourceforge.pmd.lang.document.TextDocument;
import net.sourceforge.pmd.lang.java.JavaLanguageModule;
import net.sourceforge.pmd.lang.java.ast.ASTCompilationUnit;
import net.sourceforge.pmd.lang.java.ast.ASTExecutableDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTFieldDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTMethodCall;
import net.sourceforge.pmd.lang.java.ast.ASTMethodDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTAssignableExpr.ASTNamedReferenceExpr;
import net.sourceforge.pmd.lang.java.ast.ASTTypeDeclaration;
import net.sourceforge.pmd.lang.java.ast.ASTVariableId;
import net.sourceforge.pmd.lang.java.metrics.JavaMetrics;
import net.sourceforge.pmd.lang.java.symbols.JFieldSymbol;
import net.sourceforge.pmd.lang.java.symbols.JVariableSymbol;
import net.sourceforge.pmd.lang.metrics.MetricsUtil;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Static metrics of one Java file revision, computed on the PMD 7 AST.
 *
 * <p>Class-level metrics are computed for the file's main type: the top-level type whose simple
 * name equals the file name, or else the first top-level type.</p>
 * <ul>
 *   <li>WMC, TCC, NCSS_CLASS: PMD {@code JavaMetrics} (WEIGHED_METHOD_COUNT, TIGHT_CLASS_COHESION,
 *       NCSS) of the main type.</li>
 *   <li>CBO: PMD {@code JavaMetrics.FAN_OUT} of the main type (number of distinct other classes
 *       the class depends on, i.e. efferent coupling).</li>
 *   <li>RFC (Chidamber and Kemerer, 1994): size of the response set, i.e. the methods and
 *       constructors declared in the main type plus the distinct methods they invoke
 *       (an invoked method is identified by its name and number of arguments).</li>
 *   <li>LCOM (Chidamber and Kemerer, 1994): for the methods declared in the main type, the number of
 *       method pairs that use no common instance field of the type minus the number of pairs that
 *       share at least one, or 0 if negative.</li>
 *   <li>CYCLO_SUM: sum of the McCabe cyclomatic complexity (PMD {@code JavaMetrics.CYCLO}) of all
 *       methods and constructors in the file.</li>
 * </ul>
 * <p>A metric that cannot be computed is absent from the result (missing value); no defaults are
 * substituted.</p>
 */
public final class StandardStaticMetrics {

    public static final String[] NAMES = {"WMC", "TCC", "RFC", "LCOM", "CBO", "NCSS_CLASS", "CYCLO_SUM"};

    private final JavaLanguageModule javaLanguage = JavaLanguageModule.getInstance();
    private final LanguageProcessor javaProcessor =
            javaLanguage.createProcessor(javaLanguage.newPropertyBundle());

    /** Result of one file: metric values (absent = missing) and a status code. */
    public static final class Result {
        public final Map<String, Double> values = new LinkedHashMap<>();
        public String status = "OK";
    }

    public Result compute(String filePath, String content) {
        Result r = new Result();
        ASTCompilationUnit cu;
        try (TextDocument doc = TextDocument.readOnlyString(content, FileId.fromPathLikeString(filePath),
                javaLanguage.getDefaultVersion());
             LanguageProcessorRegistry lpr = LanguageProcessorRegistry.singleton(javaProcessor)) {
            Parser.ParserTask task = new Parser.ParserTask(doc, SemanticErrorReporter.noop(), lpr);
            cu = (ASTCompilationUnit) javaProcessor.services().getParser().parse(task);
            return computeOn(cu, filePath, r);
        } catch (Exception e) {
            r.values.clear();
            r.status = "PARSE_ERROR";
            return r;
        }
    }

    private Result computeOn(ASTCompilationUnit cu, String filePath, Result r) {
        ASTTypeDeclaration main = mainType(cu, filePath);
        if (main == null) {
            r.status = "NO_TYPE";
            return r;
        }
        put(r, "WMC", () -> MetricsUtil.computeMetric(JavaMetrics.WEIGHED_METHOD_COUNT, main).doubleValue());
        put(r, "TCC", () -> MetricsUtil.computeMetric(JavaMetrics.TIGHT_CLASS_COHESION, main).doubleValue());
        put(r, "NCSS_CLASS", () -> MetricsUtil.computeMetric(JavaMetrics.NCSS, main).doubleValue());
        put(r, "CBO", () -> MetricsUtil.computeMetric(JavaMetrics.FAN_OUT, main).doubleValue());
        put(r, "RFC", () -> (double) rfc(main));
        put(r, "LCOM", () -> (double) lcom(main));
        put(r, "CYCLO_SUM", () -> {
            double sum = 0;
            for (ASTExecutableDeclaration op : cu.descendants(ASTExecutableDeclaration.class)
                    .crossFindBoundaries().toList()) {
                sum += MetricsUtil.computeMetric(JavaMetrics.CYCLO, op).doubleValue();
            }
            return sum;
        });
        return r;
    }

    private interface Compute {
        double get() throws Exception;
    }

    private static void put(Result r, String name, Compute c) {
        try {
            double v = c.get();
            if (Double.isFinite(v)) {
                r.values.put(name, v);
            }
        } catch (Exception | StackOverflowError e) {
            // leave missing
        }
    }

    static ASTTypeDeclaration mainType(ASTCompilationUnit cu, String filePath) {
        String base = filePath.substring(filePath.lastIndexOf('/') + 1);
        if (base.endsWith(".java")) {
            base = base.substring(0, base.length() - 5);
        }
        List<ASTTypeDeclaration> top = cu.getTypeDeclarations().toList();
        for (ASTTypeDeclaration t : top) {
            if (base.equals(t.getSimpleName())) {
                return t;
            }
        }
        return top.isEmpty() ? null : top.get(0);
    }

    /** Operations (methods and constructors) declared directly in the type. */
    private static List<ASTExecutableDeclaration> ownOperations(ASTTypeDeclaration type) {
        return type.getOperations().toList();
    }

    static int rfc(ASTTypeDeclaration type) {
        List<ASTExecutableDeclaration> ops = ownOperations(type);
        Set<String> invoked = new HashSet<>();
        for (ASTExecutableDeclaration op : ops) {
            for (ASTMethodCall call : op.descendants(ASTMethodCall.class).crossFindBoundaries().toList()) {
                invoked.add(call.getMethodName() + "/" + call.getArguments().size());
            }
        }
        return ops.size() + invoked.size();
    }

    static int lcom(ASTTypeDeclaration type) {
        Set<String> instanceFields = new HashSet<>();
        for (ASTFieldDeclaration fd : type.getDeclarations(ASTFieldDeclaration.class).toList()) {
            if (!fd.isStatic()) {
                for (ASTVariableId id : fd.getVarIds().toList()) {
                    instanceFields.add(id.getName());
                }
            }
        }
        List<ASTMethodDeclaration> methods = type.getDeclarations(ASTMethodDeclaration.class).toList();
        List<Set<String>> used = new ArrayList<>();
        for (ASTMethodDeclaration m : methods) {
            Set<String> u = new HashSet<>();
            for (ASTNamedReferenceExpr ref : m.descendants(ASTNamedReferenceExpr.class).crossFindBoundaries().toList()) {
                String name = ref.getName();
                if (!instanceFields.contains(name)) {
                    continue;
                }
                JVariableSymbol sym = ref.getReferencedSym();
                if (sym == null) {
                    u.add(name); // unresolved: name matches an instance field of the type
                } else if (sym instanceof JFieldSymbol f && !f.isStatic()
                        && f.getEnclosingClass().equals(type.getSymbol())) {
                    u.add(name);
                }
            }
            used.add(u);
        }
        int p = 0;
        int q = 0;
        for (int i = 0; i < used.size(); i++) {
            for (int j = i + 1; j < used.size(); j++) {
                Set<String> a = used.get(i);
                boolean shares = false;
                for (String f : used.get(j)) {
                    if (a.contains(f)) {
                        shares = true;
                        break;
                    }
                }
                if (shares) {
                    q++;
                } else {
                    p++;
                }
            }
        }
        return Math.max(p - q, 0);
    }
}
