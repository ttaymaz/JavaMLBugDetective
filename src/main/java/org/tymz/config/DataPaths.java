package org.tymz.config;

/**
 * Locations of the frozen datasets read by the experiment runners in
 * {@code org.tymz.main}.
 *
 * The data directory holds {@code arff/<project>-dataset.arff} and
 * {@code revision_metadata/<project>-revisions.csv}, the layout of the
 * {@code datasets/} folder in the replication package. It is resolved from,
 * in order: the system property {@code jml.data.dir}, the environment
 * variable {@code JML_DATA_DIR}, and the default {@code data}. The two
 * subdirectories can also be set individually with {@code jml.arff.dir} /
 * {@code JML_ARFF_DIR} and {@code jml.metadata.dir} / {@code JML_METADATA_DIR}.
 *
 * Example: {@code java -Djml.data.dir=/path/to/package/datasets -cp ... org.tymz.main.SignificanceExperiment gson hybrid 1}
 *
 * @author Turgay TAYMAZ
 * @author Assoc. Prof. Dr. Kökten Ulaş BIRANT (Advisor)
 * @version 1.0.0
 */
public final class DataPaths {

    private DataPaths() {
    }

    /** Directory containing {@code <project>-dataset.arff}, with a trailing slash. */
    public static String arffDir() {
        return withSlash(lookup("jml.arff.dir", "JML_ARFF_DIR", dataDir() + "arff"));
    }

    /** Directory containing {@code <project>-revisions.csv}, with a trailing slash. */
    public static String metadataDir() {
        return withSlash(lookup("jml.metadata.dir", "JML_METADATA_DIR", dataDir() + "revision_metadata"));
    }

    private static String dataDir() {
        return withSlash(lookup("jml.data.dir", "JML_DATA_DIR", "data"));
    }

    private static String lookup(String property, String environment, String fallback) {
        String value = System.getProperty(property);
        if (value == null || value.isEmpty()) {
            value = System.getenv(environment);
        }
        return (value == null || value.isEmpty()) ? fallback : value;
    }

    private static String withSlash(String path) {
        return path.endsWith("/") ? path : path + "/";
    }
}
