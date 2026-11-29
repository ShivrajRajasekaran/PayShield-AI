package com.payshield.mltraining;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * docs/evaluation-results.md is written by several generators (evaluate, benchmark, comparison-d). Each owns one block
 * between {@code <!-- name:start -->} and {@code <!-- name:end -->}: re-running one replaces only its block, in place,
 * and a missing block is appended. Everything outside the markers is left untouched.
 */
final class ReportSections {
    private ReportSections() {}

    static void replace(Path file, String name, String markdown) throws IOException {
        String start = "<!-- " + name + ":start -->", end = "<!-- " + name + ":end -->";
        String block = start + "\n" + markdown.strip() + "\n" + end;
        String doc = Files.exists(file) ? Files.readString(file) : "";
        int s = doc.indexOf(start), e = doc.indexOf(end);
        String updated = s >= 0 && e > s
            ? doc.substring(0, s) + block + doc.substring(e + end.length())
            : (doc.isBlank() ? "" : doc.stripTrailing() + "\n\n") + block + "\n";
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        Files.writeString(file, updated.replace("\r\n", "\n"));         // %n is CRLF on Windows: same bytes on every OS
    }
}
