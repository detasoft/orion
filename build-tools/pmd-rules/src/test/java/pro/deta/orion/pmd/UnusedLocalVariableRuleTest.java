package pro.deta.orion.pmd;

import net.sourceforge.pmd.PMDConfiguration;
import net.sourceforge.pmd.PmdAnalysis;
import net.sourceforge.pmd.lang.document.FileId;
import net.sourceforge.pmd.lang.rule.RuleSet;
import net.sourceforge.pmd.reporting.Report;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UnusedLocalVariableRuleTest {
    @Test
    void reportsOrdinaryUnusedVariablesAndPreservesExplicitExemptions() {
        Report report = analyze("""
                class Example {
                    void run() {
                        int surplus = 1;
                        int used = 2;
                        int ignoredValue = 3;
                        int unusedValue = 4;
                        System.out.println(used);
                    }
                }
                """);
        assertEquals(1, report.getViolations().size());
        assertTrue(report.getViolations().get(0).getDescription().contains("surplus"));
    }

    @Test
    void countsTypedAndInferredResourcesAsUsedButChecksTheirBodies() {
        Report report = analyze("""
                class Example {
                    void run() throws Exception {
                        try (AutoCloseable authority = () -> {}; var scope = new java.io.StringReader("")) {
                            int surplus = 1;
                        }
                        AutoCloseable existing = () -> {};
                        try (existing) {}
                    }
                }
                """);
        assertEquals(1, report.getViolations().size());
        assertTrue(report.getViolations().get(0).getDescription().contains("surplus"));
    }

    @Test
    void checksDeclarationsNestedInsideResourceInitializersAndOrdinaryCloseables() {
        Report report = analyze("""
                class Example {
                    void run() throws Exception {
                        AutoCloseable abandoned = () -> {};
                        try (AutoCloseable authority = new AutoCloseable() {
                            public void close() { int nested = 1; }
                        }) {}
                    }
                }
                """);
        assertEquals(2, report.getViolations().size());
        assertTrue(report.getViolations().get(0).getDescription().contains("abandoned"));
        assertTrue(report.getViolations().get(1).getDescription().contains("nested"));
    }

    private static Report analyze(String source) {
        PMDConfiguration configuration = new PMDConfiguration();
        configuration.setIgnoreIncrementalAnalysis(true);
        configuration.setThreads(1);
        try (PmdAnalysis analysis = PmdAnalysis.create(configuration)) {
            RuleSet rules = analysis.newRuleSetLoader().loadFromResource("orion-pmd.xml");
            analysis.addRuleSet(RuleSet.forSingleRule(rules.getRuleByName("UnusedLocalVariable")));
            analysis.files().addSourceFile(FileId.fromPathLikeString("Example.java"), source);
            Report report = analysis.performAnalysisAndCollectReport();
            assertTrue(report.getProcessingErrors().isEmpty(), report.getProcessingErrors().toString());
            assertTrue(report.getConfigurationErrors().isEmpty(), report.getConfigurationErrors().toString());
            return report;
        }
    }
}
