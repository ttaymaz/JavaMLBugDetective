package org.tymz.main;

import weka.classifiers.CostMatrix;
import weka.classifiers.Evaluation;
import weka.classifiers.meta.CostSensitiveClassifier;
import weka.classifiers.trees.RandomForest;
import weka.core.Attribute;
import weka.core.Instances;
import weka.filters.Filter;
import weka.filters.unsupervised.attribute.Remove;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/**
 * Label-noise sensitivity with asymmetric, structured noise, complementing
 * the symmetric injection of NoiseSensitivityExperiment.java.
 *
 * Only clean-to-buggy flips are injected, which is the direction of the SZZ
 * label errors measured in the 398-sample audit (false positives). The noise
 * level is the share of positive labels that are injected after injection:
 * k = round(level * P / (1 - level)) clean instances are relabelled buggy,
 * capped at the number of clean instances (the realised k is reported).
 *
 * Modes (which clean instances are flipped):
 *   uniform   - chosen uniformly at random.
 *   commit    - whole commits chosen at random; all clean file revisions of a
 *               chosen commit are flipped together (the last commit only
 *               partially, to reach exactly k). Models commit-level
 *               misattribution, where one commit is blamed for many files.
 *   test      - clean revisions of test files (path containing "/test/")
 *               first, in random order, then the remaining clean revisions in
 *               random order. Models test-only changes labelled buggy.
 *   symmetric - the injection of NoiseSensitivityExperiment.java (k =
 *               round(level * N / 2) flips in each direction), included so
 *               that the noisy-label results of that runner can be checked
 *               against this one.
 *
 * Pipeline: CostSensitiveClassifier 10:1 wrapping RandomForest-100, no SMOTE,
 * 10-fold CV with the same fold assignment as Evaluation.crossValidateModel
 * for the given seed. The seed selects the flipped instances and is reused as
 * the RandomForest seed and the CV seed. Each run is scored twice: against
 * the noisy labels used for training (comparable with
 * NoiseSensitivityExperiment.java) and against the original labels.
 *
 * Usage: java org.tymz.main.StructuredNoiseExperiment <project> <featureset> <uniform|commit|test|symmetric> <level> <seed>
 * Prints one CSV row to stdout:
 *   project,featureset,mode,level,seed,flipped,
 *   tp,fp,tn,fn,precision,recall,f1,mcc,roc_auc,pr_auc            (noisy labels)
 *   orig_tp,orig_fp,orig_tn,orig_fn,orig_precision,orig_recall,orig_f1,orig_mcc,orig_roc_auc,orig_pr_auc
 *
 * @author Turgay TAYMAZ
 * @author Assoc. Prof. Dr. Kökten Ulaş BIRANT (Advisor)
 * @version 1.0.0
 */
public class StructuredNoiseExperiment {

    private static final String ARFF_DIR = "../jml-research/datasets/JML-BugDB-v1.1/arff/";
    private static final String METADATA_DIR =
        "../jml-research/paper/paper1_IST_methodology/r2_experiments/revision_metadata/";
    private static final String ROW_ID = "ROW_ID";
    private static final int FOLDS = 10;

    public static void main(String[] args) throws Exception {
        if (args.length != 5) {
            System.err.println("Usage: StructuredNoiseExperiment <project> <featureset> <uniform|commit|test|symmetric> <level> <seed>");
            System.exit(1);
        }
        String project = args[0];
        String featureSet = args[1];
        String mode = args[2];
        double level = Double.parseDouble(args[3]);
        int seed = Integer.parseInt(args[4]);

        Instances data = CrossValidationExperiment.selectFeatures(
            CrossValidationExperiment.loadDataset(ARFF_DIR + project + "-dataset.arff"),
            CrossValidationExperiment.resolveFeatures(featureSet));
        int n = data.numInstances();

        String[] commits = new String[n];
        String[] paths = new String[n];
        loadMetadata(METADATA_DIR + project + "-revisions.csv", commits, paths);

        int positiveClassIndex = 1;
        if (data.classAttribute().value(0).toLowerCase().contains("true") ||
            data.classAttribute().value(0).toLowerCase().contains("buggy")) {
            positiveClassIndex = 0;
        }

        double[] originalLabels = new double[n];
        for (int i = 0; i < n; i++) originalLabels[i] = data.instance(i).classValue();

        int flipped = injectNoise(data, mode, level, seed, positiveClassIndex, commits, paths);

        // Append a row identifier after the class attribute so that each test
        // instance can be scored against its original label. Randomisation and
        // stratification depend only on the instance count and class values,
        // so the folds are the same as those of crossValidateModel.
        data.insertAttributeAt(new Attribute(ROW_ID), data.numAttributes());
        int rowIdIndex = data.numAttributes() - 1;
        for (int i = 0; i < n; i++) data.instance(i).setValue(rowIdIndex, i);

        Random random = new Random(seed);
        Instances cvData = new Instances(data);
        cvData.randomize(random);
        cvData.stratify(FOLDS);

        Remove dropRowId = new Remove();
        dropRowId.setAttributeIndices(String.valueOf(rowIdIndex + 1));
        dropRowId.setInputFormat(data);
        Instances header = Filter.useFilter(new Instances(data, 0), dropRowId);

        Evaluation noisyEval = new Evaluation(Filter.useFilter(data, dropRowId));
        Evaluation origEval = new Evaluation(Filter.useFilter(data, dropRowId));

        for (int fold = 0; fold < FOLDS; fold++) {
            Instances train = Filter.useFilter(cvData.trainCV(FOLDS, fold, random), dropRowId);
            Instances testWithId = cvData.testCV(FOLDS, fold);
            Instances test = Filter.useFilter(testWithId, dropRowId);

            noisyEval.setPriors(train);
            origEval.setPriors(train);

            CostSensitiveClassifier model = buildModel(seed);
            model.buildClassifier(train);
            noisyEval.evaluateModel(model, test);

            Instances testOrig = new Instances(header, test.numInstances());
            for (int i = 0; i < test.numInstances(); i++) {
                testOrig.add(test.instance(i));
                int row = (int) testWithId.instance(i).value(rowIdIndex);
                testOrig.instance(i).setClassValue(originalLabels[row]);
            }
            origEval.evaluateModel(model, testOrig);
        }

        int p = positiveClassIndex;
        System.out.printf(Locale.US,
            "%s,%s,%s,%.2f,%d,%d,%.1f,%.1f,%.1f,%.1f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.1f,%.1f,%.1f,%.1f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f%n",
            project, featureSet, mode, level, seed, flipped,
            noisyEval.numTruePositives(p), noisyEval.numFalsePositives(p),
            noisyEval.numTrueNegatives(p), noisyEval.numFalseNegatives(p),
            noisyEval.precision(p), noisyEval.recall(p), noisyEval.fMeasure(p),
            noisyEval.matthewsCorrelationCoefficient(p),
            noisyEval.areaUnderROC(p), noisyEval.areaUnderPRC(p),
            origEval.numTruePositives(p), origEval.numFalsePositives(p),
            origEval.numTrueNegatives(p), origEval.numFalseNegatives(p),
            origEval.precision(p), origEval.recall(p), origEval.fMeasure(p),
            origEval.matthewsCorrelationCoefficient(p),
            origEval.areaUnderROC(p), origEval.areaUnderPRC(p));
    }

    /** Returns the number of labels changed. */
    private static int injectNoise(Instances data, String mode, double level, int seed,
                                   int positiveClassIndex, String[] commits, String[] paths) {
        int n = data.numInstances();
        int negativeClassIndex = 1 - positiveClassIndex;
        List<Integer> positiveIdx = new ArrayList<>();
        List<Integer> negativeIdx = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if ((int) data.instance(i).classValue() == positiveClassIndex) positiveIdx.add(i);
            else negativeIdx.add(i);
        }
        if (level <= 0.0) {
            return 0;
        }

        if (mode.equals("symmetric")) {
            int k = (int) Math.round(level * n / 2.0);
            int kPosToNeg = Math.min(k, positiveIdx.size());
            int kNegToPos = Math.min(k, negativeIdx.size());
            Collections.shuffle(positiveIdx, new Random(seed));
            Collections.shuffle(negativeIdx, new Random(seed));
            for (int i = 0; i < kPosToNeg; i++) data.instance(positiveIdx.get(i)).setClassValue(negativeClassIndex);
            for (int i = 0; i < kNegToPos; i++) data.instance(negativeIdx.get(i)).setClassValue(positiveClassIndex);
            return kPosToNeg + kNegToPos;
        }

        int k = (int) Math.round(level * positiveIdx.size() / (1.0 - level));
        k = Math.min(k, negativeIdx.size());

        List<Integer> flipOrder = new ArrayList<>();
        Random random = new Random(seed);
        switch (mode) {
            case "uniform":
                flipOrder.addAll(negativeIdx);
                Collections.shuffle(flipOrder, random);
                break;
            case "commit": {
                Map<String, List<Integer>> byCommit = new LinkedHashMap<>();
                for (int i : negativeIdx) byCommit.computeIfAbsent(commits[i], c -> new ArrayList<>()).add(i);
                List<String> commitOrder = new ArrayList<>(byCommit.keySet());
                Collections.shuffle(commitOrder, random);
                for (String c : commitOrder) flipOrder.addAll(byCommit.get(c));
                break;
            }
            case "test": {
                List<Integer> testFiles = new ArrayList<>();
                List<Integer> others = new ArrayList<>();
                for (int i : negativeIdx) (paths[i].contains("/test/") ? testFiles : others).add(i);
                Collections.shuffle(testFiles, random);
                Collections.shuffle(others, random);
                flipOrder.addAll(testFiles);
                flipOrder.addAll(others);
                break;
            }
            default:
                throw new IllegalArgumentException("Unknown mode: " + mode);
        }
        for (int i = 0; i < k; i++) data.instance(flipOrder.get(i)).setClassValue(positiveClassIndex);
        return k;
    }

    private static void loadMetadata(String path, String[] commits, String[] paths) throws Exception {
        try (BufferedReader reader = new BufferedReader(new FileReader(path))) {
            String header = reader.readLine();
            if (header == null || !header.equals("row_index,file_revision_id,commit_hash,commit_date,file_path,is_buggy")) {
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
                commits[row] = parts[2];
                paths[row] = parts[4].substring(0, parts[4].lastIndexOf(','));
                count++;
            }
            if (count != commits.length) {
                throw new IllegalStateException("Metadata has " + count + " rows, dataset has " + commits.length);
            }
        }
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
