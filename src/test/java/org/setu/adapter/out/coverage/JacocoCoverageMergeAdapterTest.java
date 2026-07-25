package org.setu.adapter.out.coverage;

import org.jacoco.core.data.ExecutionDataWriter;
import org.jacoco.core.instr.Instrumenter;
import org.jacoco.core.runtime.LoggerRuntime;
import org.jacoco.core.runtime.RuntimeData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.setu.core.domain.CoverageReportReference;
import org.setu.core.domain.exception.CoverageMergeException;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises {@link JacocoCoverageMergeAdapter} against JaCoCo's real Java API
 * — compiling a tiny fixture class in-process, instrumenting and running it
 * (twice, independently, simulating two separate workers each exercising a
 * different method), and merging the two resulting {@code .exec} files —
 * rather than mocking JaCoCo's own classes, per this adapter's own design
 * rationale (see its Javadoc): the whole point of this adapter is gluing
 * together real JaCoCo library calls correctly, which a mock cannot verify.
 */
class JacocoCoverageMergeAdapterTest {

    private static final String FIXTURE_CLASS_NAME = "CoverageFixtureTarget";
    private static final String FIXTURE_SOURCE = """
            public class %s {
                public static int methodOne() {
                    return 1;
                }
                public static int methodTwo() {
                    return 2;
                }
            }
            """.formatted(FIXTURE_CLASS_NAME);

    private final JacocoCoverageMergeAdapter adapter = new JacocoCoverageMergeAdapter();

    @Test
    void emptyRawReportsReturnsEmptyWithoutTouchingTheClassesDirectory(@TempDir Path tempDir) throws IOException {
        Path classesDir = tempDir.resolve("classes");
        compileFixture(classesDir);

        Optional<CoverageReportReference> result = adapter.merge(List.of(), classesDir, tempDir);

        assertTrue(result.isEmpty());
    }

    @Test
    void missingClassesDirectoryReturnsEmptyEvenWithRealRawReports(@TempDir Path tempDir) {
        // The location only needs to exist as a Path value here: classesDirectory
        // is checked before any raw report is ever read, per this port's contract.
        CoverageReportReference rawReport = new CoverageReportReference(tempDir.resolve("never-read.exec"), "jacoco-exec");
        Path missingClassesDir = tempDir.resolve("does-not-exist");

        Optional<CoverageReportReference> result = adapter.merge(List.of(rawReport), missingClassesDir, tempDir);

        assertTrue(result.isEmpty());
    }

    @Test
    void emptyClassesDirectoryWithNoClassFilesReturnsEmpty(@TempDir Path tempDir) throws IOException {
        Path emptyClassesDir = Files.createDirectory(tempDir.resolve("classes"));
        Files.writeString(emptyClassesDir.resolve("readme.txt"), "not a class file");
        CoverageReportReference rawReport = new CoverageReportReference(tempDir.resolve("never-read.exec"), "jacoco-exec");

        Optional<CoverageReportReference> result = adapter.merge(List.of(rawReport), emptyClassesDir, tempDir);

        assertTrue(result.isEmpty());
    }

    @Test
    void corruptExecFileWithGenuineInputSurfacesAsCoverageMergeException(@TempDir Path tempDir) throws IOException {
        Path classesDir = tempDir.resolve("classes");
        compileFixture(classesDir);
        Path corruptExecFile = tempDir.resolve("corrupt.exec");
        Files.write(corruptExecFile, new byte[] {0, 1, 2, 3, 4, 5}, StandardOpenOption.CREATE);
        CoverageReportReference rawReport = new CoverageReportReference(corruptExecFile, "jacoco-exec");

        assertThrows(CoverageMergeException.class, () -> adapter.merge(List.of(rawReport), classesDir, tempDir));
    }

    /**
     * The central proof this whole feature exists for: two independently
     * produced {@code .exec} files — one where only {@code methodOne} ran,
     * one where only {@code methodTwo} ran, exactly mirroring two Docker
     * workers each running a different subset of a batch's tests against
     * the same compiled classes — merge into a single report where
     * <em>both</em> methods show as covered, proving a real merge occurred
     * rather than one worker's data simply winning.
     */
    @Test
    void mergesTwoIndependentExecFilesIntoOneReportCoveringMethodsFromBoth(@TempDir Path tempDir) throws Exception {
        Path classesDir = tempDir.resolve("classes");
        byte[] originalBytes = compileFixture(classesDir);

        Path execFileOne = tempDir.resolve("worker-1.exec");
        Path execFileTwo = tempDir.resolve("worker-2.exec");
        runInstrumentedAndRecordExec(originalBytes, "methodOne", execFileOne);
        runInstrumentedAndRecordExec(originalBytes, "methodTwo", execFileTwo);

        CoverageReportReference rawOne = new CoverageReportReference(execFileOne, "jacoco-exec");
        CoverageReportReference rawTwo = new CoverageReportReference(execFileTwo, "jacoco-exec");

        Optional<CoverageReportReference> result = adapter.merge(List.of(rawOne, rawTwo), classesDir, tempDir);

        assertTrue(result.isPresent());
        CoverageReportReference merged = result.get();
        assertEquals("jacoco-xml", merged.format());
        Path expectedPath = tempDir.resolve("target/site/jacoco/jacoco.xml");
        assertEquals(expectedPath, merged.location());
        assertTrue(Files.isRegularFile(expectedPath), "merged report must actually be written to disk");

        String xml = Files.readString(expectedPath, StandardCharsets.UTF_8);
        assertEquals(2, maxMethodCounterCovered(xml),
                "both methodOne (from worker 1) and methodTwo (from worker 2) must show as covered "
                        + "in the merged report, proving a genuine merge rather than one file's data winning:\n" + xml);

        assertFalse(Files.exists(execFileOne), "staged raw exec files must be cleaned up after a successful merge");
        assertFalse(Files.exists(execFileTwo), "staged raw exec files must be cleaned up after a successful merge");
    }

    /**
     * @return the highest {@code covered} value found on any {@code type="METHOD"}
     * counter in the report — the report-level (outermost) counter always
     * reports the run's total, so this is equivalent to reading that one
     * counter without needing a full (and DTD-fetching) XML parse.
     */
    private static int maxMethodCounterCovered(String xml) {
        Pattern methodCounter = Pattern.compile("<counter type=\"METHOD\" missed=\"\\d+\" covered=\"(\\d+)\"");
        Matcher matcher = methodCounter.matcher(xml);
        int max = -1;
        while (matcher.find()) {
            max = Math.max(max, Integer.parseInt(matcher.group(1)));
        }
        return max;
    }

    /**
     * Compiles {@link #FIXTURE_SOURCE} in-process (via the JDK's own
     * {@link JavaCompiler}, always available since this project requires a
     * full JDK, not a JRE) into {@code classesDir}, returning the resulting
     * {@code .class} file's original (uninstrumented) bytes for later
     * instrumentation.
     */
    private static byte[] compileFixture(Path classesDir) throws IOException {
        Files.createDirectories(classesDir);
        Path sourceFile = classesDir.resolve(FIXTURE_CLASS_NAME + ".java");
        Files.writeString(sourceFile, FIXTURE_SOURCE, StandardCharsets.UTF_8);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            fileManager.setLocation(StandardLocation.CLASS_OUTPUT, List.of(classesDir.toFile()));
            Iterable<? extends JavaFileObject> units =
                    fileManager.getJavaFileObjectsFromFiles(List.of(sourceFile.toFile()));
            boolean success = compiler.getTask(null, fileManager, null, null, null, units).call();
            if (!success) {
                throw new IOException("failed to compile fixture source for " + FIXTURE_CLASS_NAME);
            }
        }
        Files.delete(sourceFile);
        return Files.readAllBytes(classesDir.resolve(FIXTURE_CLASS_NAME + ".class"));
    }

    /**
     * Instruments {@code originalBytes}, loads and runs the instrumented
     * class in an isolated {@link MemoryClassLoader} invoking only {@code
     * methodToInvoke}, then writes the resulting raw execution data to
     * {@code execFileOut} — simulating one worker's isolated {@code
     * target/jacoco.exec} output for a batch that only ran the test(s)
     * corresponding to that one method.
     */
    private static void runInstrumentedAndRecordExec(byte[] originalBytes, String methodToInvoke, Path execFileOut)
            throws Exception {
        LoggerRuntime runtime = new LoggerRuntime();
        Instrumenter instrumenter = new Instrumenter(runtime);
        byte[] instrumented = instrumenter.instrument(originalBytes, FIXTURE_CLASS_NAME);

        RuntimeData data = new RuntimeData();
        runtime.startup(data);
        try {
            MemoryClassLoader loader = new MemoryClassLoader();
            loader.addDefinition(FIXTURE_CLASS_NAME, instrumented);
            Class<?> loadedClass = loader.loadClass(FIXTURE_CLASS_NAME);
            Method method = loadedClass.getMethod(methodToInvoke);
            method.invoke(null);
        } finally {
            runtime.shutdown();
        }

        try (OutputStream out = Files.newOutputStream(execFileOut)) {
            ExecutionDataWriter writer = new ExecutionDataWriter(out);
            data.collect(writer, writer, false);
            writer.flush();
        }
    }

    /**
     * Loads exactly one, in-memory-supplied class definition by name,
     * falling back to the parent loader for everything else (JDK classes
     * the fixture's own bytecode references) — the standard minimal
     * classloader shape used to run freshly-instrumented bytecode without
     * writing it back to disk.
     */
    private static final class MemoryClassLoader extends ClassLoader {
        private final Map<String, byte[]> definitions = new HashMap<>();

        void addDefinition(String name, byte[] bytes) {
            definitions.put(name, bytes);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            byte[] bytes = definitions.get(name);
            if (bytes != null) {
                Class<?> defined = defineClass(name, bytes, 0, bytes.length);
                if (resolve) {
                    resolveClass(defined);
                }
                return defined;
            }
            return super.loadClass(name, resolve);
        }
    }
}
