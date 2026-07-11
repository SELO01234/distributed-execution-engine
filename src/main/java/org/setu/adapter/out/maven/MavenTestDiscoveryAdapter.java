package org.setu.adapter.out.maven;

import org.setu.core.domain.ProjectMetadata;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.TestUnitId;
import org.setu.core.domain.exception.TestDiscoveryException;
import org.setu.core.ports.out.TestDiscoveryPort;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * {@link TestDiscoveryPort} adapter for Maven + JUnit projects.
 *
 * <p>Discovers tests by scanning each candidate module's conventional
 * {@code src/test/java} directory for {@code .java} files whose simple name
 * matches Maven Surefire's default test-inclusion patterns, without
 * compiling or executing anything:
 * <ul>
 *     <li>{@code Test*.java}</li>
 *     <li>{@code *Test.java}</li>
 *     <li>{@code *Tests.java}</li>
 *     <li>{@code *TestCase.java}</li>
 * </ul>
 *
 * <p><b>Known simplification:</b> discovery is class-level only, one
 * {@link TestUnit} per matching file (produced via {@link TestUnit#ofClass}).
 * Determining which methods within a class are actually {@code @Test}
 * annotated would require parsing or compiling the test source, which is out
 * of scope for this pass; a deeper implementation could add this later via
 * an annotation processor or bytecode/AST scanning (e.g. JavaParser or ASM)
 * without changing this adapter's shape.
 */
public final class MavenTestDiscoveryAdapter implements TestDiscoveryPort {

    private static final String TEST_SOURCE_ROOT = "src/test/java";

    private static final List<Pattern> TEST_FILE_NAME_PATTERNS = List.of(
            Pattern.compile("^Test.*\\.java$"),
            Pattern.compile("^.*Test\\.java$"),
            Pattern.compile("^.*Tests\\.java$"),
            Pattern.compile("^.*TestCase\\.java$")
    );

    /**
     * Matches a {@code package} declaration at the start of a line. Known
     * simplification: this is a lightweight text scan, not a real Java parser,
     * so a commented-out {@code package ...;} statement sitting alone on its
     * own line inside a block comment (no leading {@code *}) could false-match
     * before the real declaration. Accepted for this pass; a future upgrade to
     * AST/bytecode-based discovery (see class Javadoc) would remove this class
     * of edge case entirely.
     */
    private static final Pattern PACKAGE_DECLARATION = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;");

    /**
     * Discovers every Maven test source file for the project described by
     * {@code projectMetadata}, scanning its root {@code src/test/java}
     * directory and, for a multi-module project, the same conventional
     * directory under each of {@link ProjectMetadata#modules()}.
     *
     * @param projectMetadata the metadata previously collected by a
     *                        {@link org.setu.core.ports.out.ProjectAnalysisPort}
     * @return one class-level {@link TestUnit} per matching test source file,
     * sorted by fully-qualified test class name for deterministic output, with
     * duplicates removed (e.g. from overlapping or self-referencing module
     * declarations that would otherwise cause the same directory to be
     * scanned twice); an empty list if no {@code src/test/java} directory
     * exists anywhere in the project, or if none of the files found match the
     * naming convention
     * @throws TestDiscoveryException if a {@code src/test/java} directory
     *                                exists but cannot be read (e.g. an I/O
     *                                error while walking it or reading a
     *                                candidate file)
     */
    @Override
    public List<TestUnit> discoverTests(ProjectMetadata projectMetadata) {
        Path projectRoot = projectMetadata.projectPath().normalize();

        List<Path> testRoots = new ArrayList<>();
        testRoots.add(projectRoot.resolve(TEST_SOURCE_ROOT));
        projectMetadata.modules().forEach(module -> testRoots.add(resolveModuleTestRoot(projectRoot, module)));

        return testRoots.stream()
                .flatMap(testRoot -> scanTestRoot(testRoot).stream())
                .distinct()
                .sorted(Comparator.comparing(TestUnit::testClassName))
                .toList();
    }

    /**
     * Resolves a {@code <module>} entry against the project root, rejecting
     * any value that would escape it (an absolute path, or a {@code ..}
     * traversal) rather than silently scanning an arbitrary filesystem
     * location a malformed or malicious {@code pom.xml} could name.
     *
     * @throws TestDiscoveryException if {@code module} resolves outside
     *                                 {@code projectRoot}
     */
    private static Path resolveModuleTestRoot(Path projectRoot, String module) {
        Path moduleRoot = projectRoot.resolve(module).normalize();
        if (!moduleRoot.startsWith(projectRoot)) {
            throw new TestDiscoveryException(
                    "Module '" + module + "' resolves outside the project root " + projectRoot + ": " + moduleRoot);
        }
        return moduleRoot.resolve(TEST_SOURCE_ROOT);
    }

    /**
     * Scans a single {@code src/test/java} directory for matching test files.
     *
     * @return the test units found under {@code testRoot}; an empty list if
     * {@code testRoot} does not exist
     * @throws TestDiscoveryException if {@code testRoot} exists but cannot be
     *                                walked or a candidate file cannot be read
     */
    private List<TestUnit> scanTestRoot(Path testRoot) {
        if (!Files.isDirectory(testRoot)) {
            return List.of();
        }

        try (Stream<Path> paths = Files.walk(testRoot)) {
            return paths
                    .filter(Files::isRegularFile)
                    .filter(path -> matchesTestNamingConvention(path.getFileName().toString()))
                    .map(this::toTestUnit)
                    .toList();
        } catch (IOException | UncheckedIOException e) {
            throw new TestDiscoveryException("Failed to scan test directory " + testRoot, e);
        }
    }

    private static boolean matchesTestNamingConvention(String fileName) {
        for (Pattern pattern : TEST_FILE_NAME_PATTERNS) {
            if (pattern.matcher(fileName).matches()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Builds a class-level {@link TestUnit} for a discovered test source
     * file, deriving its fully-qualified class name from the file's
     * {@code package} declaration (if any) plus its simple file name.
     *
     * @throws TestDiscoveryException if the file cannot be read
     */
    private TestUnit toTestUnit(Path testFile) {
        String simpleName = simpleClassName(testFile);
        String packageName = readPackageName(testFile);
        String fullyQualifiedName = packageName.isEmpty() ? simpleName : packageName + "." + simpleName;
        return TestUnit.ofClass(new TestUnitId(fullyQualifiedName), fullyQualifiedName);
    }

    private static String simpleClassName(Path testFile) {
        String fileName = testFile.getFileName().toString();
        return fileName.substring(0, fileName.length() - ".java".length());
    }

    private String readPackageName(Path testFile) {
        String content;
        try {
            content = Files.readString(testFile);
        } catch (IOException e) {
            throw new TestDiscoveryException("Failed to read candidate test file " + testFile, e);
        }
        Matcher matcher = PACKAGE_DECLARATION.matcher(content);
        return matcher.find() ? matcher.group(1) : "";
    }
}
