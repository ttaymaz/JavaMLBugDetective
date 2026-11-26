package org.tymz.main;

import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.tymz.metric.StandardStaticMetrics;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Recomputes the seven static metrics of a frozen JML-BugDB ARFF file from the file contents in
 * the project's Git repository, using {@link StandardStaticMetrics}, and writes a new ARFF file in
 * the same row order. Process features and labels are copied unchanged. Static metrics that cannot
 * be computed are written as missing values ('?'); RELATIVE_CHURN, which divides by NCSS_CLASS, is
 * recomputed from the new NCSS_CLASS.
 *
 * <p>Usage: RecomputeStaticMetrics &lt;repoDir&gt; &lt;revisions.csv&gt; &lt;in.arff&gt; &lt;out.arff&gt;
 * &lt;per-row.csv&gt; [threads]</p>
 *
 * <p>revisions.csv is the row mapping produced by export_revision_metadata.py (columns row_index,
 * file_revision_id, commit_hash, commit_date, file_path, is_buggy), in ARFF row order.</p>
 */
public class RecomputeStaticMetrics {

    public static void main(String[] args) throws Exception {
        if (args.length < 5) {
            System.err.println("Usage: RecomputeStaticMetrics <repoDir> <revisions.csv> <in.arff> <out.arff> <per-row.csv> [threads]");
            System.exit(1);
        }
        File repoDir = new File(args[0]);
        int threads = args.length > 5 ? Integer.parseInt(args[5]) : 8;

        List<String[]> meta = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new FileReader(args[1]))) {
            String line = br.readLine(); // header
            while ((line = br.readLine()) != null) {
                // file paths contain no commas in the three projects; checked below
                String[] f = line.split(",", -1);
                if (f.length != 6) {
                    throw new IllegalStateException("Unexpected CSV row: " + line);
                }
                meta.add(f);
            }
        }

        List<String> header = new ArrayList<>();
        List<String[]> rows = new ArrayList<>();
        List<String> attrs = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new FileReader(args[2]))) {
            String line;
            boolean data = false;
            while ((line = br.readLine()) != null) {
                String s = line.trim();
                if (!data) {
                    header.add(line);
                    if (s.toLowerCase(Locale.ROOT).startsWith("@attribute")) {
                        attrs.add(s.split("\\s+")[1]);
                    } else if (s.toLowerCase(Locale.ROOT).startsWith("@data")) {
                        data = true;
                    }
                } else if (!s.isEmpty() && !s.startsWith("%")) {
                    rows.add(s.split(",", -1));
                }
            }
        }
        if (rows.size() != meta.size()) {
            throw new IllegalStateException("ARFF rows " + rows.size() + " != mapping rows " + meta.size());
        }
        Map<String, Integer> ix = new HashMap<>();
        for (int i = 0; i < attrs.size(); i++) {
            ix.put(attrs.get(i), i);
        }
        for (int i = 0; i < rows.size(); i++) {
            String label = rows.get(i)[rows.get(i).length - 1];
            String expected = "1".equals(meta.get(i)[5]) ? "buggy" : "clean";
            if (!label.equals(expected)) {
                throw new IllegalStateException("Label mismatch at row " + i);
            }
        }

        StandardStaticMetrics.Result[] results = new StandardStaticMetrics.Result[rows.size()];
        long t0 = System.currentTimeMillis();
        try (Repository repo = new FileRepositoryBuilder().setGitDir(new File(repoDir, ".git")).build()) {
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            List<Future<?>> futures = new ArrayList<>();
            int chunk = (rows.size() + threads - 1) / threads;
            for (int t = 0; t < threads; t++) {
                final int from = t * chunk;
                final int to = Math.min(rows.size(), from + chunk);
                futures.add(pool.submit(() -> {
                    StandardStaticMetrics calc = new StandardStaticMetrics();
                    try (ObjectReader reader = repo.newObjectReader(); RevWalk rw = new RevWalk(reader)) {
                        for (int i = from; i < to; i++) {
                            String hash = meta.get(i)[2];
                            String path = meta.get(i)[4];
                            StandardStaticMetrics.Result r;
                            String content = readFile(repo, reader, rw, hash, path);
                            if (content == null) {
                                r = new StandardStaticMetrics.Result();
                                r.status = "NO_CONTENT";
                            } else {
                                r = calc.compute(path, content);
                            }
                            results[i] = r;
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
            pool.shutdown();
        }
        long ms = System.currentTimeMillis() - t0;

        int relChurn = ix.getOrDefault("RELATIVE_CHURN", -1);
        try (PrintWriter out = new PrintWriter(args[3], StandardCharsets.UTF_8);
             PrintWriter csv = new PrintWriter(args[4], StandardCharsets.UTF_8)) {
            for (String h : header) {
                out.println(h);
            }
            csv.println("row_index,file_revision_id,status," + String.join(",", StandardStaticMetrics.NAMES));
            for (int i = 0; i < rows.size(); i++) {
                String[] row = rows.get(i).clone();
                StandardStaticMetrics.Result r = results[i];
                StringBuilder sb = new StringBuilder();
                sb.append(i).append(',').append(meta.get(i)[1]).append(',').append(r.status);
                for (String name : StandardStaticMetrics.NAMES) {
                    Double v = r.values.get(name);
                    String cell = v == null ? "?" : fmt(v);
                    row[ix.get(name)] = cell;
                    sb.append(',').append(v == null ? "" : fmt(v));
                }
                if (relChurn >= 0) {
                    Double ncss = r.values.get("NCSS_CLASS");
                    double la = Double.parseDouble(row[ix.get("LINES_ADDED")]);
                    double ld = Double.parseDouble(row[ix.get("LINES_DELETED")]);
                    row[relChurn] = ncss == null ? "?" : fmt(ncss > 0 ? (la + ld) / ncss : 0.0);
                }
                out.println(String.join(",", row));
                csv.println(sb);
            }
        }
        Map<String, Integer> status = new HashMap<>();
        for (StandardStaticMetrics.Result r : results) {
            status.merge(r.status, 1, Integer::sum);
        }
        System.out.println("rows=" + rows.size() + " status=" + status + " time_ms=" + ms);
    }

    private static String readFile(Repository repo, ObjectReader reader, RevWalk rw, String hash, String path)
            throws Exception {
        RevCommit commit = rw.parseCommit(ObjectId.fromString(hash));
        try (TreeWalk tw = TreeWalk.forPath(reader, path, commit.getTree())) {
            if (tw == null) {
                return null;
            }
            byte[] bytes = reader.open(tw.getObjectId(0)).getBytes();
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static String fmt(double v) {
        if (v == Math.rint(v) && Math.abs(v) < 1e15) {
            return String.valueOf((long) v);
        }
        return String.format(Locale.ROOT, "%.6f", v);
    }
}
