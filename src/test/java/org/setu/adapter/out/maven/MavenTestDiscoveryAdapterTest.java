package org.setu.adapter.out.maven;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.setu.core.domain.ProjectMetadata;
import org.setu.core.domain.TestUnit;
import org.setu.core.domain.exception.TestDiscoveryException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MavenTestDiscoveryAdapterTest {

    private final MavenTestDiscoveryAdapter adapter = new MavenTestDiscoveryAdapter();

    @Test
    void discoversClassLevelTestsMatchingSurefireNamingConventions(@TempDir Path projectRoot) throws IOException {
        Path testRoot = projectRoot.resolve("src/test/java/org/example");
        Files.createDirectories(testRoot);
        writeClass(testRoot, "FooTest.java", "org.example", "FooTest");
        writeClass(testRoot, "TestBar.java", "org.example", "TestBar");
        writeClass(testRoot, "BazTests.java", "org.example", "BazTests");
        writeClass(testRoot, "QuxTestCase.java", "org.example", "QuxTestCase");
        writeClass(testRoot, "Helper.java", "org.example", "Helper");

        List<TestUnit> discovered = adapter.discoverTests(ProjectMetadata.of(projectRoot, "maven"));

        List<String> classNames = discovered.stream().map(TestUnit::testClassName).toList();
        assertEquals(List.of(
                "org.example.BazTests",
                "org.example.FooTest",
                "org.example.QuxTestCase",
                "org.example.TestBar"
        ), classNames);
        assertTrue(discovered.stream().noneMatch(TestUnit::isMethodLevel));
    }

    @Test
    void derivesFullyQualifiedNameFromPackageDeclaration(@TempDir Path projectRoot) throws IOException {
        Path testRoot = projectRoot.resolve("src/test/java/org/example/nested");
        Files.createDirectories(testRoot);
        writeClass(testRoot, "NestedTest.java", "org.example.nested", "NestedTest");

        List<TestUnit> discovered = adapter.discoverTests(ProjectMetadata.of(projectRoot, "maven"));

        assertEquals(1, discovered.size());
        assertEquals("org.example.nested.NestedTest", discovered.get(0).testClassName());
        assertEquals("org.example.nested.NestedTest", discovered.get(0).id().value());
    }

    @Test
    void fallsBackToSimpleNameWhenNoPackageDeclarationPresent(@TempDir Path projectRoot) throws IOException {
        Path testRoot = projectRoot.resolve("src/test/java");
        Files.createDirectories(testRoot);
        Files.writeString(testRoot.resolve("DefaultPackageTest.java"), "class DefaultPackageTest {}\n");

        List<TestUnit> discovered = adapter.discoverTests(ProjectMetadata.of(projectRoot, "maven"));

        assertEquals(1, discovered.size());
        assertEquals("DefaultPackageTest", discovered.get(0).testClassName());
    }

    @Test
    void returnsEmptyListWhenNoTestDirectoryExists(@TempDir Path projectRoot) {
        List<TestUnit> discovered = adapter.discoverTests(ProjectMetadata.of(projectRoot, "maven"));

        assertEquals(List.of(), discovered);
    }

    @Test
    void returnsEmptyListWhenTestDirectoryHasNoMatchingFiles(@TempDir Path projectRoot) throws IOException {
        Path testRoot = projectRoot.resolve("src/test/java/org/example");
        Files.createDirectories(testRoot);
        writeClass(testRoot, "Helper.java", "org.example", "Helper");

        List<TestUnit> discovered = adapter.discoverTests(ProjectMetadata.of(projectRoot, "maven"));

        assertEquals(List.of(), discovered);
    }

    @Test
    void discoversTestsAcrossModulesForMultiModuleProject(@TempDir Path projectRoot) throws IOException {
        Path moduleATests = projectRoot.resolve("module-a/src/test/java/org/example/a");
        Path moduleBTests = projectRoot.resolve("module-b/src/test/java/org/example/b");
        Files.createDirectories(moduleATests);
        Files.createDirectories(moduleBTests);
        writeClass(moduleATests, "AlphaTest.java", "org.example.a", "AlphaTest");
        writeClass(moduleBTests, "BetaTest.java", "org.example.b", "BetaTest");

        ProjectMetadata metadata = new ProjectMetadata(projectRoot, "maven",
                List.of("module-a", "module-b"), java.util.Map.of());

        List<TestUnit> discovered = adapter.discoverTests(metadata);

        List<String> classNames = discovered.stream().map(TestUnit::testClassName).toList();
        assertEquals(List.of("org.example.a.AlphaTest", "org.example.b.BetaTest"), classNames);
    }

    @Test
    void moduleWithNoTestDirectoryOnDiskContributesNoTestsWithoutThrowing(@TempDir Path projectRoot) throws IOException {
        Path rootTests = projectRoot.resolve("src/test/java/org/example");
        Files.createDirectories(rootTests);
        writeClass(rootTests, "RootTest.java", "org.example", "RootTest");
        // "module-a" is declared in metadata but never created on disk.
        ProjectMetadata metadata = new ProjectMetadata(projectRoot, "maven", List.of("module-a"), java.util.Map.of());

        List<TestUnit> discovered = adapter.discoverTests(metadata);

        assertEquals(List.of("org.example.RootTest"),
                discovered.stream().map(TestUnit::testClassName).toList());
    }

    @Test
    void moduleNameContainingASubdirectorySeparatorIsResolvedCorrectly(@TempDir Path projectRoot) throws IOException {
        Path nestedModuleTests = projectRoot.resolve("group/module-a/src/test/java/org/example");
        Files.createDirectories(nestedModuleTests);
        writeClass(nestedModuleTests, "NestedModuleTest.java", "org.example", "NestedModuleTest");
        ProjectMetadata metadata = new ProjectMetadata(projectRoot, "maven",
                List.of("group/module-a"), java.util.Map.of());

        List<TestUnit> discovered = adapter.discoverTests(metadata);

        assertEquals(List.of("org.example.NestedModuleTest"),
                discovered.stream().map(TestUnit::testClassName).toList());
    }

    @Test
    void rejectsAModuleThatResolvesOutsideTheProjectRoot(@TempDir Path projectRoot) {
        ProjectMetadata metadata = new ProjectMetadata(projectRoot, "maven",
                List.of("../escaped"), java.util.Map.of());

        assertThrows(TestDiscoveryException.class, () -> adapter.discoverTests(metadata));
    }

    @Test
    void fileMatchingMultipleNamingPatternsIsDiscoveredExactlyOnce(@TempDir Path projectRoot) throws IOException {
        Path testRoot = projectRoot.resolve("src/test/java/org/example");
        Files.createDirectories(testRoot);
        // Matches both "Test*.java" and "*Test.java" simultaneously.
        writeClass(testRoot, "TestFooTest.java", "org.example", "TestFooTest");

        List<TestUnit> discovered = adapter.discoverTests(ProjectMetadata.of(projectRoot, "maven"));

        assertEquals(List.of("org.example.TestFooTest"),
                discovered.stream().map(TestUnit::testClassName).toList());
    }

    @Test
    void fullyQualifiedNameUsesDeclaredPackageEvenWhenItDiffersFromDirectoryLocation(@TempDir Path projectRoot)
            throws IOException {
        Path testRoot = projectRoot.resolve("src/test/java/wrong/directory");
        Files.createDirectories(testRoot);
        writeClass(testRoot, "MisplacedTest.java", "org.example.actual", "MisplacedTest");

        List<TestUnit> discovered = adapter.discoverTests(ProjectMetadata.of(projectRoot, "maven"));

        assertEquals(List.of("org.example.actual.MisplacedTest"),
                discovered.stream().map(TestUnit::testClassName).toList());
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void throwsWhenTestDirectoryCannotBeRead(@TempDir Path projectRoot) throws IOException, InterruptedException {
        Path testRoot = projectRoot.resolve("src/test/java");
        Files.createDirectories(testRoot);
        writeClass(testRoot, "FooTest.java", "org.example", "FooTest");

        String user = System.getProperty("user.name");
        runIcacls(testRoot, "/deny", user + ":(RX)");
        try {
            ProjectMetadata metadata = ProjectMetadata.of(projectRoot, "maven");
            assertThrows(TestDiscoveryException.class, () -> adapter.discoverTests(metadata));
        } finally {
            runIcacls(testRoot, "/remove:d", user);
        }
    }

    private static void runIcacls(Path path, String... args) throws IOException, InterruptedException {
        String[] command = new String[args.length + 2];
        command[0] = "icacls";
        command[1] = path.toString();
        System.arraycopy(args, 0, command, 2, args.length);
        Process process = new ProcessBuilder(command).inheritIO().start();
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IOException("icacls " + String.join(" ", command) + " failed with exit code " + exitCode
                    + " — the permission-denial test setup/cleanup did not do what it was expected to");
        }
    }

    private static void writeClass(Path directory, String fileName, String packageName, String simpleName)
            throws IOException {
        Files.writeString(directory.resolve(fileName),
                "package " + packageName + ";\n\nclass " + simpleName + " {}\n");
    }
}
