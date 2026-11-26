package org.tymz.main;

import org.tymz.config.DataPaths;

import weka.classifiers.CostMatrix;
import weka.classifiers.Evaluation;
import weka.classifiers.meta.CostSensitiveClassifier;
import weka.classifiers.trees.RandomForest;
import weka.core.Instances;
import weka.core.converters.ArffLoader;
import weka.filters.Filter;
import weka.filters.unsupervised.attribute.Remove;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Single-cell 10-fold cross-validation runner for the reported pipeline
 * (CostSensitiveClassifier 10:1 wrapping RandomForest, no SMOTE) with a
 * configurable feature set and RandomForest hyperparameters. Used for the
 * per-feature process-metric ablation and the RandomForest hyperparameter
 * sensitivity analysis.
 *
 * With the default hyperparameters (100 trees, unlimited depth, Weka's
 * default number of features per split) the pipeline is identical to
 * SignificanceExperiment.java, and the feature sets hybrid-minus-AGE and
 * process-minus-AGE are identical to AgeAblationExperiment.java. The seed
 * sets both the RandomForest seed and the CV fold assignment.
 *
 * Feature sets: static, process, hybrid, or any of these with
 * "-minus-FEATURE" appended (e.g. hybrid-minus-NDEV).
 *
 * Usage: java org.tymz.main.CrossValidationExperiment <project> <featureset> <seed> [numTrees maxDepth numFeatures]
 *   numTrees    default 100
 *   maxDepth    default 0 (unlimited)
 *   numFeatures default 0 (Weka default: floor(log2(#features)) + 1)
 * Prints one CSV row to stdout:
 *   project,featureset,numtrees,maxdepth,numfeatures,seed,tp,fp,tn,fn,precision,recall,f1,mcc,roc_auc,pr_auc
 *
 * @author Turgay TAYMAZ
 * @author Assoc. Prof. Dr. Kökten Ulaş BIRANT (Advisor)
 * @version 1.0.0
 */
public class CrossValidationExperiment {

    private static final String[] STATIC_FEATURES = {
        "WMC", "CBO", "RFC", "LCOM", "TCC", "NCSS_CLASS", "CYCLO_SUM"
    };
    private static final String[] PROCESS_FEATURES = {
        "NR", "NDEV", "AGE", "EXP", "LINES_ADDED", "LINES_DELETED", "HUNK_COUNT"
    };

    private static final String BASE_DIR = DataPaths.arffDir();

    public static void main(String[] args) throws Exception {
        if (args.length != 3 && args.length != 6) {
            System.err.println("Usage: CrossValidationExperiment <project> <featureset> <seed> [numTrees maxDepth numFeatures]");
            System.exit(1);
        }
        String project = args[0];
        String featureSet = args[1];
        int seed = Integer.parseInt(args[2]);
        int numTrees = args.length == 6 ? Integer.parseInt(args[3]) : 100;
        int maxDepth = args.length == 6 ? Integer.parseInt(args[4]) : 0;
        int numFeatures = args.length == 6 ? Integer.parseInt(args[5]) : 0;

        Instances data = selectFeatures(loadDataset(BASE_DIR + project + "-dataset.arff"), resolveFeatures(featureSet));

        RandomForest rf = new RandomForest();
        rf.setNumIterations(numTrees);
        rf.setMaxDepth(maxDepth);
        rf.setNumFeatures(numFeatures);
        rf.setSeed(seed);

        CostSensitiveClassifier costSensitive = new CostSensitiveClassifier();
        costSensitive.setClassifier(rf);

        CostMatrix costMatrix = new CostMatrix(2);
        costMatrix.setCell(0, 0, 0.0);
        costMatrix.setCell(0, 1, 1.0);
        costMatrix.setCell(1, 0, 10.0);
        costMatrix.setCell(1, 1, 0.0);
        costSensitive.setCostMatrix(costMatrix);

        Evaluation eval = new Evaluation(data);
        eval.crossValidateModel(costSensitive, data, 10, new Random(seed));

        int positiveClassIndex = 1;
        if (data.classAttribute().value(0).toLowerCase().contains("true") ||
            data.classAttribute().value(0).toLowerCase().contains("buggy")) {
            positiveClassIndex = 0;
        }

        System.out.printf(Locale.US, "%s,%s,%d,%d,%d,%d,%.1f,%.1f,%.1f,%.1f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f%n",
            project, featureSet, numTrees, maxDepth, numFeatures, seed,
            eval.numTruePositives(positiveClassIndex),
            eval.numFalsePositives(positiveClassIndex),
            eval.numTrueNegatives(positiveClassIndex),
            eval.numFalseNegatives(positiveClassIndex),
            eval.precision(positiveClassIndex),
            eval.recall(positiveClassIndex),
            eval.fMeasure(positiveClassIndex),
            eval.matthewsCorrelationCoefficient(positiveClassIndex),
            eval.areaUnderROC(positiveClassIndex),
            eval.areaUnderPRC(positiveClassIndex));
    }

    static String[] resolveFeatures(String featureSet) {
        int plus = featureSet.indexOf("-plus-");
        if (plus >= 0) {
            // e.g. hybrid-plus-STATIC_MISSING: the base set plus one extra attribute of the dataset
            List<String> features = new ArrayList<>(Arrays.asList(resolveFeatures(featureSet.substring(0, plus))));
            features.add(featureSet.substring(plus + "-plus-".length()));
            return features.toArray(new String[0]);
        }
        String base = featureSet;
        String dropped = null;
        int idx = featureSet.indexOf("-minus-");
        if (idx >= 0) {
            base = featureSet.substring(0, idx);
            dropped = featureSet.substring(idx + "-minus-".length());
        }
        List<String> features = new ArrayList<>();
        switch (base) {
            case "static": features.addAll(Arrays.asList(STATIC_FEATURES)); break;
            case "process": features.addAll(Arrays.asList(PROCESS_FEATURES)); break;
            case "hybrid":
                features.addAll(Arrays.asList(STATIC_FEATURES));
                features.addAll(Arrays.asList(PROCESS_FEATURES));
                break;
            default:
                throw new IllegalArgumentException("Unknown feature set: " + featureSet);
        }
        if (dropped != null && !features.remove(dropped)) {
            throw new IllegalArgumentException("Feature " + dropped + " is not in " + base);
        }
        return features.toArray(new String[0]);
    }

    static Instances loadDataset(String filePath) throws Exception {
        ArffLoader loader = new ArffLoader();
        loader.setSource(new FileInputStream(new File(filePath)));
        Instances data = loader.getDataSet();
        if (data.classIndex() == -1) {
            for (int i = 0; i < data.numAttributes(); i++) {
                if (data.attribute(i).name().toLowerCase().contains("buggy")) {
                    data.setClassIndex(i);
                    break;
                }
            }
            if (data.classIndex() == -1) {
                data.setClassIndex(data.numAttributes() - 1);
            }
        }
        return data;
    }

    static Instances selectFeatures(Instances originalData, String[] features) throws Exception {
        Instances data = new Instances(originalData);
        String className = data.classAttribute().name();

        StringBuilder indicesToRemove = new StringBuilder();
        for (int i = 0; i < data.numAttributes(); i++) {
            String attrName = data.attribute(i).name();
            boolean keep = attrName.equals(className) || Arrays.asList(features).contains(attrName);
            if (!keep) {
                if (indicesToRemove.length() > 0) indicesToRemove.append(",");
                indicesToRemove.append(i + 1);
            }
        }
        if (indicesToRemove.length() > 0) {
            Remove removeFilter = new Remove();
            removeFilter.setAttributeIndices(indicesToRemove.toString());
            removeFilter.setInputFormat(data);
            data = Filter.useFilter(data, removeFilter);
        }
        return data;
    }
}
