package org.tymz.metric;

import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.RawTextComparator;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.util.io.DisabledOutputStream;
import org.tymz.db.DatabaseManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/**
 * Computes the static metrics of every Java file revision of a commit and stores them in the
 * database, using {@link StandardStaticMetrics} (PMD 7 AST; WMC, TCC, RFC, LCOM, CBO, NCSS_CLASS,
 * CYCLO_SUM by their standard definitions).
 *
 * <p>The metrics are computed from the file's content at the commit for every file revision of the
 * commit recorded in the database, so that each dataset row gets the metrics of the file it
 * describes. A metric that cannot be computed (the file does not exist at the commit, cannot be
 * parsed, declares no type, or the metric is undefined for the type) is not stored, i.e. it is a
 * missing value; no defaults are substituted.</p>
 *
 * @author Turgay TAYMAZ
 * @author Assoc. Prof. Dr. Kökten Ulaş BIRANT (Advisor)
 * @version 2.0.0
 */
public class StaticMetricsCalculator {

    private final DatabaseManager dbManager;
    private final Repository repository;
    private final StandardStaticMetrics metrics = new StandardStaticMetrics();

    public StaticMetricsCalculator(DatabaseManager dbManager, Repository repository) {
        this.dbManager = dbManager;
        this.repository = repository;
    }

    public void calculateAndSaveMetrics(RevCommit commit) throws IOException {
        try {
            registerChangedFiles(commit);
            try (ObjectReader reader = repository.newObjectReader()) {
                for (Map.Entry<Long, String> rev : dbManager.getFileRevisionsOfCommit(commit.getName()).entrySet()) {
                    String filePath = rev.getValue();
                    if (!filePath.endsWith(".java")) {
                        continue;
                    }
                    String content = readFile(reader, commit, filePath);
                    if (content == null) {
                        continue; // file does not exist at this commit (e.g. a deletion): all missing
                    }
                    StandardStaticMetrics.Result r = metrics.compute(filePath, content);
                    for (Map.Entry<String, Double> m : r.values.entrySet()) {
                        dbManager.insertMetric(rev.getKey(), m.getKey(), m.getValue(), "STATIC");
                    }
                }
            }
        } catch (SQLException e) {
            System.err.println("Error storing static metrics at commit " + commit.getName().substring(0, 7) + ": " + e.getMessage());
        }
    }

    /**
     * Records a file revision for every added or modified Java file of the commit's first-parent
     * diff that the process-metric extraction did not record (as in earlier versions of this class,
     * so that the set of file revisions is unchanged).
     */
    private void registerChangedFiles(RevCommit commit) throws IOException, SQLException {
        if (commit.getParentCount() == 0) {
            return;
        }
        try (DiffFormatter diffFormatter = new DiffFormatter(DisabledOutputStream.INSTANCE)) {
            diffFormatter.setRepository(repository);
            diffFormatter.setDiffComparator(RawTextComparator.DEFAULT);
            diffFormatter.setDetectRenames(true);
            List<DiffEntry> diffs = diffFormatter.scan(commit.getParent(0).getTree(), commit.getTree());
            for (DiffEntry diff : diffs) {
                if ((diff.getChangeType() == DiffEntry.ChangeType.ADD || diff.getChangeType() == DiffEntry.ChangeType.MODIFY)
                        && diff.getNewPath().endsWith(".java")
                        && dbManager.getFileRevisionId(diff.getNewPath(), commit.getName()) == -1) {
                    dbManager.insertFileRevision(diff.getNewPath(), commit.getName(), "ADD", 0, 0);
                }
            }
        }
    }

    private String readFile(ObjectReader reader, RevCommit commit, String path) throws IOException {
        try (TreeWalk tw = TreeWalk.forPath(reader, path, commit.getTree())) {
            if (tw == null) {
                return null;
            }
            return new String(reader.open(tw.getObjectId(0)).getBytes(), StandardCharsets.UTF_8);
        }
    }
}
