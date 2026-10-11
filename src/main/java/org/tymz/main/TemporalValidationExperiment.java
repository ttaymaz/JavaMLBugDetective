package org.tymz.main;

import weka.classifiers.CostMatrix;
import weka.classifiers.Evaluation;
import weka.classifiers.meta.CostSensitiveClassifier;
import weka.classifiers.trees.RandomForest;
import weka.core.Instances;

import java.io.BufferedReader;
import java.io.FileReader;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Time-ordered evaluation of the reported pipeline (CostSensitiveClassifier
 * 10:1 wrapping RandomForest-100, no SMOTE) on the frozen ARFF snapshot.
 *
 * Instances are ordered by commit date using the per-row revision metadata
 * produced by export_revision_metadata.py (same row order as the ARFF). The
 * timeline is cut only where the commit date changes, so the file revisions
 * of one commit are never split between training and test data.
 *
 * Schemes:
 *   rolling - the timeline is divided into 10 consecutive blocks of roughly
 *             equal size; for k = 1..9 a model is trained on blocks 0..k-1
 *             and tested on block k. The confusion matrix is pooled over the
 *             nine test blocks, as Weka pools it over cross-validation folds.
 *   holdout - a single split: the earliest ~80% of instances for training,
 *             the remaining ~20% for testing.
 *
 * The seed sets the RandomForest seed only; the splits are deterministic.
 *
 * Optional label-maturity window (maturityDays > 0): test instances whose
 * commit date lies within maturityDays before the latest commit date of the
 * project's data are removed from every test block. SZZ can label a change
 * as bug-introducing only once its fix has been committed, so the labels of
 * the most recent changes are the least complete. Training data and block
 * boundaries are unchanged; a block left without test instances is skipped.
 * The scheme column then reads e.g. "rolling-m365".
 *
 * Feature sets: static, process, hybrid, or any of these with
 * "-minus-FEATURE" appended (e.g. hybrid-minus-AGE).
 *
 * Usage: java org.tymz.main.TemporalValidationExperiment <project> <featureset> <rolling|holdout> <seed> [maturityDays]
 * Prints one CSV row to stdout:
 *   project,featureset,scheme,seed,tp,fp,tn,fn,precision,recall,f1,mcc,roc_auc,pr_auc
 * and one line per train/test step to stderr:
 *   STEP,k,trainSize,testSize,testPositives,firstTestDate,lastTestDate,mcc,roc_auc,pr_auc
 * ROC-AUC and PR-AUC are computed from the predicted class probabilities and
 * do not depend on the decision threshold.
 *
 * @author Turgay TAYMAZ
 * @author Assoc. Prof. Dr. Kökten Ulaş BIRANT (Advisor)
 * @version 1.0.0
 */
public class TemporalValidationExperiment {

    private static final String ARFF_DIR = "../jml-research/datasets/JML-BugDB-v1.1/arff/";
    private static final String METADATA_DIR =
        "../jml-research/paper/paper1_IST_methodology/r2_experiments/revision_metadata/";

    private static final int ROLLING_BLOCKS = 10;
    private static final double HOLDOUT_TRAIN_FRACTION = 0.8;

    public static void main(String[] args) throws Exception {
        if (args.length != 4 && args.length != 5) {
            System.err.println("Usage: TemporalValidationExperiment <project> <featureset> <rolling|holdout> <seed> [maturityDays]");
            System.exit(1);
        }
        String project = args[0];
        String featureSet = args[1];
        String scheme = args[2];
        int seed = Integer.parseInt(args[3]);
        int maturityDays = args.length == 5 ? Integer.parseInt(args[4]) : 0;
        String schemeLabel = maturityDays > 0 ? scheme + "-m" + maturityDays : scheme;

        Instances data = CrossValidationExperiment.selectFeatures(
            CrossValidationExperiment.loadDataset(ARFF_DIR + project + "-dataset.arff"),
            CrossValidationExperiment.resolveFeatures(featureSet));
        String[] dates = loadCommitDates(METADATA_DIR + project + "-revisions.csv", data.numInstances());

        Integer[] order = new Integer[data.numInstances()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, Comparator.comparing((Integer i) -> dates[i]).thenComparing(i -> i));

        String testCutoff = LocalDateTime.parse(dates[order[order.length - 1]])
            .minusDays(maturityDays).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);

        List<Integer> cuts = new ArrayList<>();
        switch (scheme) {
            case "rolling":
                for (int b = 1; b < ROLLING_BLOCKS; b++) {
                    cuts.add(alignToCommitBoundary(order, dates, (int) Math.round((double) b * order.length / ROLLING_BLOCKS)));
                }
                cuts.add(order.length);
                break;
            case "holdout":
                cuts.add(alignToCommitBoundary(order, dates, (int) Math.round(HOLDOUT_TRAIN_FRACTION * order.length)));
                cuts.add(order.length);
                break;
            default:
                System.err.println("Unknown scheme: " + scheme);
                System.exit(1);
                return;
        }

        int positiveClassIndex = 1;
        if (data.classAttribute().value(0).toLowerCase().contains("true") ||
            data.classAttribute().value(0).toLowerCase().contains("buggy")) {
            positiveClassIndex = 0;
        }

        Evaluation pooled = new Evaluation(data);
        for (int k = 0; k + 1 < cuts.size(); k++) {
            int trainEnd = cuts.get(k);
            int testEnd = cuts.get(k + 1);
            Instances train = subset(data, order, 0, trainEnd);
            Instances test = new Instances(data, testEnd - trainEnd);
            String firstTestDate = null;
            String lastTestDate = null;
            for (int i = trainEnd; i < testEnd; i++) {
                if (maturityDays > 0 && dates[order[i]].compareTo(testCutoff) > 0) continue;
                test.add(data.instance(order[i]));
                if (firstTestDate == null) firstTestDate = dates[order[i]];
                lastTestDate = dates[order[i]];
            }
            if (test.numInstances() == 0) continue;

            CostSensitiveClassifier model = buildModel(seed);
            model.buildClassifier(train);

            Evaluation step = new Evaluation(train);
            step.evaluateModel(model, test);
            pooled.evaluateModel(model, test);

            int testPositives = 0;
            for (int i = 0; i < test.numInstances(); i++) {
                if ((int) test.instance(i).classValue() == positiveClassIndex) testPositives++;
            }
            System.err.printf(Locale.US, "STEP,%d,%d,%d,%d,%s,%s,%.4f,%.4f,%.4f%n",
                k + 1, train.numInstances(), test.numInstances(), testPositives,
                firstTestDate, lastTestDate,
                step.matthewsCorrelationCoefficient(positiveClassIndex),
                step.areaUnderROC(positiveClassIndex),
                step.areaUnderPRC(positiveClassIndex));
        }

        System.out.printf(Locale.US, "%s,%s,%s,%d,%.1f,%.1f,%.1f,%.1f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f%n",
            project, featureSet, schemeLabel, seed,
            pooled.numTruePositives(positiveClassIndex),
            pooled.numFalsePositives(positiveClassIndex),
            pooled.numTrueNegatives(positiveClassIndex),
            pooled.numFalseNegatives(positiveClassIndex),
            pooled.precision(positiveClassIndex),
            pooled.recall(positiveClassIndex),
            pooled.fMeasure(positiveClassIndex),
            pooled.matthewsCorrelationCoefficient(positiveClassIndex),
            pooled.areaUnderROC(positiveClassIndex),
            pooled.areaUnderPRC(positiveClassIndex));
    }

    /** Moves a cut position forward until it falls between two different commit dates. */
    private static int alignToCommitBoundary(Integer[] order, String[] dates, int cut) {
        while (cut > 0 && cut < order.length && dates[order[cut]].equals(dates[order[cut - 1]])) {
            cut++;
        }
        return cut;
    }

    private static String[] loadCommitDates(String path, int expectedRows) throws Exception {
        String[] dates = new String[expectedRows];
        try (BufferedReader reader = new BufferedReader(new FileReader(path))) {
            String header = reader.readLine();
            if (header == null || !header.startsWith("row_index,file_revision_id,commit_hash,commit_date")) {
                throw new IllegalStateException("Unexpected metadata header in " + path);
            }
            String line;
            int count = 0;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.split(",", 5);
                int row = Integer.parseInt(parts[0]);
                if (row != count) {
                    throw new IllegalStateException("Metadata row " + count + " has row_index " + row);
                }
                dates[row] = parts[3];
                count++;
            }
            if (count != expectedRows) {
                throw new IllegalStateException("Metadata has " + count + " rows, dataset has " + expectedRows);
            }
        }
        return dates;
    }

    private static Instances subset(Instances data, Integer[] order, int from, int to) {
        Instances out = new Instances(data, to - from);
        for (int i = from; i < to; i++) {
            out.add(data.instance(order[i]));
        }
        return out;
    }

    private static CostSensitiveClassifier buildModel(int seed) {
        RandomForest rf = new RandomForest();
        rf.setNumIterations(100);
        rf.setSeed(seed);

        CostSensitiveClassifier costSensitive = new CostSensitiveClassifier();
        costSensitive.setClassifier(rf);

        CostMatrix costMatrix = new CostMatrix(2);
        costMatrix.setCell(0, 0, 0.0);
        costMatrix.setCell(0, 1, 1.0);
        costMatrix.setCell(1, 0, 10.0);
        costMatrix.setCell(1, 1, 0.0);
        costSensitive.setCostMatrix(costMatrix);
        return costSensitive;
    }
}
