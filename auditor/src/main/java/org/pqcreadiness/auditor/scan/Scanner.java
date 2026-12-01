package org.pqcreadiness.auditor.scan;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import org.pqcreadiness.auditor.model.Finding;
import org.pqcreadiness.auditor.model.SkippedFile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Walks a Java source tree and applies the detection visitors to each source file.
 *
 * <p>Scanning is source-level (JavaParser), which is what the readiness report needs:
 * readable {@code file:line} references rather than bytecode offsets. Files that fail
 * to parse are recorded and skipped, so one unparseable file never aborts a scan.
 */
public final class Scanner {

    private final ParserConfiguration configuration;
    private final Set<String> excludedDirectoryNames;
    private final boolean skipTestSources;

    public Scanner() {
        this(Set.of());
    }

    /**
     * @param excludedDirectoryNames directory names pruned from the walk wherever they
     *                               appear under the root (e.g. {@code "target"} so a
     *                               build-integrated scan does not audit generated
     *                               sources). The default scanner excludes nothing.
     */
    public Scanner(Set<String> excludedDirectoryNames) {
        this(excludedDirectoryNames, false);
    }

    /**
     * @param excludedDirectoryNames directory names pruned from the walk wherever they appear
     * @param skipTestSources        whether to omit conventional test source roots entirely
     *                               (see {@link TestSources}). Findings from test code are
     *                               classified either way; skipping them changes the totals,
     *                               so it is off by default to keep runs comparable.
     */
    public Scanner(Set<String> excludedDirectoryNames, boolean skipTestSources) {
        this.configuration = new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_25); // you should update LanguageLevel as JavaParser version increase.
        this.excludedDirectoryNames = Set.copyOf(excludedDirectoryNames);
        this.skipTestSources = skipTestSources;
    }

    /**
     * Scan a single source root (file or directory) in two passes: parse every file and
     * build the project-wide constant table, then run detection with that table
     * available so cross-file algorithm constants ({@code Type.FIELD}) resolve.
     */
    public ScanResult scan(Path root) {
        List<SkippedFile> skippedFiles = new ArrayList<>();
        List<Path> sources = javaSources(root, skippedFiles);
        Map<String, Integer> lineCounts = new LinkedHashMap<>();

        // Pass 1: parse all files, keeping the successfully parsed units.
        List<ParsedFile> parsed = new ArrayList<>();
        for (Path source : sources) {
            parseFile(root, source, parsed, lineCounts, skippedFiles);
        }
        ConstantIndex constants = ConstantIndex.build(
                parsed.stream().map(ParsedFile::unit).toList());

        // Pass 2: detect, resolving arguments against the project-wide constant table.
        List<Finding> findings = new ArrayList<>();
        for (ParsedFile file : parsed) {
            visitFile(file, constants, findings);
        }
        return new ScanResult(findings, lineCounts, skippedFiles);
    }

    private record ParsedFile(String relativePath, CompilationUnit unit) {
    }

    private void parseFile(Path root, Path source, List<ParsedFile> parsed,
            Map<String, Integer> lineCounts, List<SkippedFile> skippedFiles) {
        String relative = relativize(root, source);
        JavaParser parser = new JavaParser(configuration);

        try {
            ParseResult<CompilationUnit> result = parser.parse(source);

            if (result.getResult().isEmpty() || !result.isSuccessful()) {
                String reason = result.getProblems().isEmpty()
                        ? "No parser diagnostic was provided."
                        : firstLine(result.getProblems().get(0).getMessage());

                skippedFiles.add(new SkippedFile(relative, reason));
                return;
            }

            int nonBlankLineCount = nonBlankLines(source);
            lineCounts.put(relative, nonBlankLineCount);
            parsed.add(new ParsedFile(relative, result.getResult().orElseThrow()));
        } catch (IOException | UncheckedIOException e) {
            skippedFiles.add(new SkippedFile(relative, exceptionReason(e, relative)));
        }
    }

    private static String firstLine(String message) {
        if (message == null || message.isBlank()) {
            return "No parser diagnostic was provided.";
        }

        int lineEnd = message.indexOf('\n');
        String firstLine = lineEnd >= 0 ? message.substring(0, lineEnd) : message;
        return firstLine.strip();
    }

    static String exceptionReason(Exception exception, String relativePath) {
        Throwable cause = exception;
        while (cause instanceof UncheckedIOException unchecked
                && unchecked.getCause() != null) {
            cause = unchecked.getCause();
        }

        if (cause instanceof FileSystemException fileSystemException) {
            String reason = fileSystemException.getReason();
            if (reason != null && !reason.isBlank()) {
                return cause.getClass().getSimpleName() + ": " + firstLine(reason);
            }
        }

        return cause.getClass().getSimpleName() + " while reading " + relativePath;
    }

    private void visitFile(ParsedFile file, ConstantIndex constants, List<Finding> findings) {
        List<ScanContext.ScopedFinding> scoped = new ArrayList<>();
        List<ScanContext.Signal> signals = new ArrayList<>();
        ScanContext ctx = new ScanContext(file.relativePath(), scoped, signals, constants);
        file.unit().accept(new DetectionVisitor(), ctx);
        merge(scoped, signals, findings);
    }

    /**
     * Attach fragility indicators to the crypto findings they qualify: a finding
     * takes every indicator signalled within its enclosing scope, provided its
     * category accepts fragility tags (primary crypto usages, not structural findings).
     */
    private static void merge(List<ScanContext.ScopedFinding> scoped,
            List<ScanContext.Signal> signals, List<Finding> out) {
        Map<String, Set<String>> byScope = new LinkedHashMap<>();
        for (ScanContext.Signal signal : signals) {
            byScope.computeIfAbsent(signal.scopeKey(), k -> new TreeSet<>()).add(signal.indicator());
        }
        for (ScanContext.ScopedFinding sf : scoped) {
            Finding finding = sf.finding();
            Set<String> inScope = byScope.get(sf.scopeKey());
            if (finding.category().acceptsFragilityTags() && inScope != null && !inScope.isEmpty()) {
                Set<String> merged = new TreeSet<>(finding.fragility());
                merged.addAll(inScope);
                out.add(finding.withFragility(List.copyOf(merged)));
            } else {
                out.add(finding);
            }
        }
    }

    private static int nonBlankLines(Path source) throws IOException {
        try (Stream<String> lines = Files.lines(source)) {
            return (int) lines.filter(line -> !line.isBlank()).count();
        }
    }

    private List<Path> javaSources(Path root, List<SkippedFile> skippedFiles) {
        if (Files.isRegularFile(root)) {
            return isJava(root) ? List.of(root) : List.of();
        }
        List<Path> sources = new ArrayList<>();
        List<SkippedFile> walkFailures = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (Files.isRegularFile(file)
                            && isJava(file)
                            && !isExcluded(root, file)
                            && (!skipTestSources
                                    || !TestSources.isTestSourcePath(relativize(root, file)))) {
                        sources.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
                    if (file.equals(root)) {
                        throw exc;
                    }
                    if (isPruned(root, file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String relative = relativize(root, file);
                    String reason = Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)
                            ? unreadableDirectoryReason(exc)
                            : exceptionReason(exc, relative);
                    walkFailures.add(new SkippedFile(relative, reason));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    if (exc == null) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (dir.equals(root)) {
                        throw exc;
                    }
                    if (!isPruned(root, dir)) {
                        walkFailures.add(new SkippedFile(relativize(root, dir), unreadableDirectoryReason(exc)));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to walk source root: " + root, e);
        }
        walkFailures.sort(Comparator.comparing(SkippedFile::path));
        skippedFiles.addAll(walkFailures);
        sources.sort(Comparator.naturalOrder());
        return sources;
    }

    private static String unreadableDirectoryReason(IOException exception) {
        return "Directory could not be read, its contents were not scanned ("
                + exception.getClass().getSimpleName() + ")";
    }

    /** Whether a directory that failed to open is one the scan would have left out anyway. */
    private boolean isPruned(Path root, Path directory) {
        return (directory.getFileName() != null
                && excludedDirectoryNames.contains(directory.getFileName().toString()))
                || isExcluded(root, directory)
                || (skipTestSources
                        && TestSources.isTestSourcePath(relativize(root, directory) + "/"));
    }

    /** Whether any directory between the root and the file has an excluded name. */
    private boolean isExcluded(Path root, Path source) {
        if (excludedDirectoryNames.isEmpty()) {
            return false;
        }
        for (Path element : root.relativize(source.getParent() == null ? source : source.getParent())) {
            if (excludedDirectoryNames.contains(element.toString())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isJava(Path path) {
        String name = path.getFileName().toString();
        return name.endsWith(".java") && !name.equals("module-info.java")
                && !name.equals("package-info.java");
    }

    private static String relativize(Path root, Path source) {
        Path base = Files.isRegularFile(root) ? root.getParent() : root;
        Path relative = (base == null ? source : base.relativize(source));
        return relative.toString().replace('\\', '/');
    }
}
