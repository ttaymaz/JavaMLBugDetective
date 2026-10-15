package org.tymz.main;

import org.tymz.config.DataPaths;

import weka.classifiers.CostMatrix;
import weka.classifiers.Evaluation;
import weka.classifiers.meta.CostSensitiveClassifier;
import weka.classifiers.trees.RandomForest;
import weka.core.Instances;
import weka.filters.Filter;
import weka.filters.unsupervised.attribute.Standardize;

import java.util.Locale;

/**
 * Cross-project evaluation of the reported pipeline (CostSensitiveClassifier
 * 10:1 wrapping RandomForest-100, no SMOTE): a model is trained on all
 * instances of one project and tested on all instances of another.
 *
 * Scaling:
 *   raw    - features as stored in the frozen ARFF files.
 *   zscore - each project's features standardised with that project's own
 *            mean and standard deviation (training and test project
 *            separately), a common way of reducing distribution differences
 *            between projects.
 *
 * The seed sets the RandomForest seed. Feature sets: static, process, hybrid,
 * or any of these with "-minus-FEATURE" appended.
 *
 * Usage: java org.tymz.main.CrossProjectExperiment <trainProject> <testProject> <featureset> <raw|zscore> <seed>
 * Prints one CSV row to stdout:
 *   train,test,featureset,scaling,seed,tp,fp,tn,fn,precision,recall,f1,mcc,roc_auc,pr_auc
 *
 * @author Turgay TAYMAZ
 * @author Assoc. Prof. Dr. Kökten Ulaş BIRANT (Advisor)
 * @version 1.0.0
 */
public class CrossProjectExperiment {

    private static final String ARFF_DIR = DataPaths.arffDir();

    public static void main(String[] args) throws Exception {
        if (args.length != 5) {
            System.err.println("Usage: CrossProjectExperiment <trainProject> <testProject> <featureset> <raw|zscore> <seed>");
            System.exit(1);
        }
        String trainProject = args[0];
        String testProject = args[1];
        String featureSet = args[2];
        String scaling = args[3];
        int seed = Integer.parseInt(args[4]);

        String[] features = CrossValidationExperiment.resolveFeatures(featureSet);
        Instances train = CrossValidationExperiment.selectFeatures(
            CrossValidationExperiment.loadDataset(ARFF_DIR + trainProject + "-dataset.arff"), features);
        Instances test = CrossValidationExperiment.selectFeatures(
            CrossValidationExperiment.loadDataset(ARFF_DIR + testProject + "-dataset.arff"), features);

        switch (scaling) {
            case "raw":
                break;
            case "zscore":
                train = standardise(train);
                test = standardise(test);
                break;
            default:
                System.err.println("Unknown scaling: " + scaling);
                System.exit(1);
                return;
        }

        RandomForest rf = new RandomForest();
        rf.setNumIterations(100);
        rf.setSeed(seed);

        CostSensitiveClassifier model = new CostSensitiveClassifier();
        model.setClassifier(rf);
        CostMatrix costMatrix = new CostMatrix(2);
        costMatrix.setCell(0, 0, 0.0);
        costMatrix.setCell(0, 1, 1.0);
        costMatrix.setCell(1, 0, 10.0);
        costMatrix.setCell(1, 1, 0.0);
        model.setCostMatrix(costMatrix);
        model.buildClassifier(train);

        Evaluation eval = new Evaluation(train);
        eval.evaluateModel(model, test);

        int p = 1;
        if (test.classAttribute().value(0).toLowerCase().contains("true") ||
            test.classAttribute().value(0).toLowerCase().contains("buggy")) {
            p = 0;
        }

        System.out.printf(Locale.US, "%s,%s,%s,%s,%d,%.1f,%.1f,%.1f,%.1f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f%n",
            trainProject, testProject, featureSet, scaling, seed,
            eval.numTruePositives(p), eval.numFalsePositives(p),
            eval.numTrueNegatives(p), eval.numFalseNegatives(p),
            eval.precision(p), eval.recall(p), eval.fMeasure(p),
            eval.matthewsCorrelationCoefficient(p),
            eval.areaUnderROC(p), eval.areaUnderPRC(p));
    }

    /** Standardises all numeric features using the statistics of the given data set only. */
    private static Instances standardise(Instances data) throws Exception {
        Standardize filter = new Standardize();
        filter.setInputFormat(data);
        return Filter.useFilter(data, filter);
    }
}
