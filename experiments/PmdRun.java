import java.nio.file.Path;
import java.util.List;
import net.sourceforge.pmd.properties.PropertyDescriptor;
import net.sourceforge.pmd.PMDConfiguration;
import net.sourceforge.pmd.PmdAnalysis;
import net.sourceforge.pmd.lang.LanguageRegistry;

/** Invoke the released PMD rule with its defaults or with the four stream exemptions removed. */
public final class PmdRun {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        var config = new PMDConfiguration();
        config.setDefaultLanguageVersion(LanguageRegistry.PMD.getLanguageById("java").getVersion("17"));
        config.setThreads(1);
        config.setIgnoreIncrementalAnalysis(true);
        config.prependAuxClasspath(args[0]);
        try (var pmd = PmdAnalysis.create(config)) {
            var rules = pmd.newRuleSetLoader().loadFromResource("category/java/errorprone.xml/CloseResource");
            var rule = rules.getRuleByName("CloseResource");
            var property = (PropertyDescriptor<List<String>>) rule.getPropertyDescriptor("allowedResourceTypes");
            if (args[1].equals("strict")) {
                var allowed = rule.getProperty(property);
                var retained = allowed.stream().filter(s -> !s.startsWith("java.util.stream.")).toList();
                if (allowed.size() - retained.size() != 4) throw new IllegalStateException(allowed.toString());
                rule.setProperty(property, retained);
            }
            pmd.addRuleSet(rules);
            for (int i = 2; i < args.length; i++)
                if (!pmd.files().addFile(Path.of(args[i]))) throw new IllegalArgumentException(args[i]);
            var report = pmd.performAnalysisAndCollectReport();
            if (rules.size() != 1 || !report.getProcessingErrors().isEmpty() || !report.getConfigurationErrors().isEmpty())
                throw new IllegalStateException(report.getProcessingErrors() + " " + report.getConfigurationErrors());
            for (var v : report.getViolations()) {
                System.out.printf("%s\t%d\t%d\t%s\t%s%n", v.getFileId().getOriginalPath(),
                        v.getBeginLine(), v.getBeginColumn(), v.getRule().getName(), v.getDescription());
            }
        }
    }
}
