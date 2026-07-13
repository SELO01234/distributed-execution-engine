package org.setu.adapter.out.maven;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.setu.core.domain.ProjectMetadata;
import org.setu.core.domain.exception.ProjectAnalysisException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MavenProjectAnalysisAdapterTest {

    private final MavenProjectAnalysisAdapter adapter = new MavenProjectAnalysisAdapter();

    @Test
    void analyzesSingleModuleProjectAndCollectsCoordinates(@TempDir Path projectRoot) throws IOException {
        writePom(projectRoot, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>demo-app</artifactId>
                    <version>1.2.3</version>
                    <packaging>jar</packaging>
                </project>
                """);

        ProjectMetadata metadata = adapter.analyze(projectRoot);

        assertEquals(projectRoot, metadata.projectPath());
        assertEquals("maven", metadata.buildTool());
        assertTrue(metadata.modules().isEmpty());
        assertFalse(metadata.isMultiModule());
        assertEquals("org.example", metadata.attributes().get("groupId"));
        assertEquals("demo-app", metadata.attributes().get("artifactId"));
        assertEquals("1.2.3", metadata.attributes().get("version"));
        assertEquals("jar", metadata.attributes().get("packaging"));
    }

    @Test
    void detectsModulesForMultiModuleProject(@TempDir Path projectRoot) throws IOException {
        writePom(projectRoot, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>demo-parent</artifactId>
                    <version>1.0.0</version>
                    <packaging>pom</packaging>
                    <modules>
                        <module>module-a</module>
                        <module>module-b</module>
                    </modules>
                </project>
                """);

        ProjectMetadata metadata = adapter.analyze(projectRoot);

        assertEquals(List.of("module-a", "module-b"), metadata.modules());
        assertTrue(metadata.isMultiModule());
    }

    @Test
    void treatsPomWithoutCoordinatesAsHavingNoAttributesForThem(@TempDir Path projectRoot) throws IOException {
        writePom(projectRoot, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                </project>
                """);

        ProjectMetadata metadata = adapter.analyze(projectRoot);

        assertTrue(metadata.attributes().isEmpty());
    }

    @Test
    void emptyModulesElementYieldsNoModulesJustLikeAnAbsentOne(@TempDir Path projectRoot) throws IOException {
        writePom(projectRoot, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>demo-parent</artifactId>
                    <version>1.0.0</version>
                    <modules></modules>
                </project>
                """);

        ProjectMetadata metadata = adapter.analyze(projectRoot);

        assertTrue(metadata.modules().isEmpty());
        assertFalse(metadata.isMultiModule());
    }

    @Test
    void detectsJavaVersionFromMavenCompilerReleaseProperty(@TempDir Path projectRoot) throws IOException {
        writePom(projectRoot, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>demo-app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <maven.compiler.release>17</maven.compiler.release>
                    </properties>
                </project>
                """);

        ProjectMetadata metadata = adapter.analyze(projectRoot);

        assertEquals("17", metadata.attributes().get("javaVersion"));
    }

    @Test
    void resolvesCompilerPluginReleasePlaceholderAgainstMavenCompilerReleaseProperty(@TempDir Path projectRoot)
            throws IOException {
        writePom(projectRoot, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>demo-app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <maven.compiler.release>21</maven.compiler.release>
                    </properties>
                    <build>
                        <plugins>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-compiler-plugin</artifactId>
                                <configuration>
                                    <release>${maven.compiler.release}</release>
                                </configuration>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """);

        ProjectMetadata metadata = adapter.analyze(projectRoot);

        assertEquals("21", metadata.attributes().get("javaVersion"));
    }

    @Test
    void compilerPluginLiteralReleaseTakesPrecedenceOverMavenCompilerReleaseProperty(@TempDir Path projectRoot)
            throws IOException {
        writePom(projectRoot, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>demo-app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <maven.compiler.release>21</maven.compiler.release>
                    </properties>
                    <build>
                        <plugins>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-compiler-plugin</artifactId>
                                <configuration>
                                    <release>17</release>
                                </configuration>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """);

        ProjectMetadata metadata = adapter.analyze(projectRoot);

        assertEquals("17", metadata.attributes().get("javaVersion"));
    }

    @Test
    void normalizesLegacyOneDotEightStyleMavenCompilerSourceProperty(@TempDir Path projectRoot) throws IOException {
        writePom(projectRoot, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>demo-app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <maven.compiler.source>1.8</maven.compiler.source>
                    </properties>
                </project>
                """);

        ProjectMetadata metadata = adapter.analyze(projectRoot);

        assertEquals("8", metadata.attributes().get("javaVersion"));
    }

    @Test
    void detectsJavaVersionFromSpringBootStyleJavaVersionProperty(@TempDir Path projectRoot) throws IOException {
        writePom(projectRoot, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>demo-app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <java.version>11</java.version>
                    </properties>
                </project>
                """);

        ProjectMetadata metadata = adapter.analyze(projectRoot);

        assertEquals("11", metadata.attributes().get("javaVersion"));
    }

    @Test
    void omitsJavaVersionAttributeWhenNoneOfTheKnownSourcesArePresent(@TempDir Path projectRoot) throws IOException {
        writePom(projectRoot, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>demo-app</artifactId>
                    <version>1.0.0</version>
                </project>
                """);

        ProjectMetadata metadata = adapter.analyze(projectRoot);

        assertFalse(metadata.attributes().containsKey("javaVersion"));
    }

    @Test
    void omitsJavaVersionAttributeRatherThanStoringAnUnparseableRawValue(@TempDir Path projectRoot)
            throws IOException {
        writePom(projectRoot, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>org.example</groupId>
                    <artifactId>demo-app</artifactId>
                    <version>1.0.0</version>
                    <properties>
                        <maven.compiler.release>not-a-version</maven.compiler.release>
                    </properties>
                </project>
                """);

        ProjectMetadata metadata = adapter.analyze(projectRoot);

        assertFalse(metadata.attributes().containsKey("javaVersion"));
    }

    @Test
    void throwsWhenRootElementIsNotProject(@TempDir Path projectRoot) throws IOException {
        writePom(projectRoot, """
                <settings>
                    <groupId>org.example</groupId>
                </settings>
                """);

        ProjectAnalysisException exception = assertThrows(ProjectAnalysisException.class,
                () -> adapter.analyze(projectRoot));

        assertTrue(exception.getMessage().contains("project"));
    }

    @Test
    void rejectsAPomContainingADoctypeDeclaration(@TempDir Path projectRoot) throws IOException {
        writePom(projectRoot, """
                <?xml version="1.0"?>
                <!DOCTYPE project [<!ENTITY x "expanded">]>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <groupId>org.example</groupId>
                    <artifactId>&x;</artifactId>
                </project>
                """);

        assertThrows(ProjectAnalysisException.class, () -> adapter.analyze(projectRoot));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void throwsWithAReadMessageRatherThanAMalformedXmlMessageWhenPomCannotBeRead(@TempDir Path projectRoot)
            throws IOException, InterruptedException {
        writePom(projectRoot, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <groupId>org.example</groupId>
                    <artifactId>demo-app</artifactId>
                </project>
                """);
        Path pomPath = projectRoot.resolve("pom.xml");

        String user = System.getProperty("user.name");
        runIcacls(pomPath, "/deny", user + ":(R)");
        try {
            ProjectAnalysisException exception = assertThrows(ProjectAnalysisException.class,
                    () -> adapter.analyze(projectRoot));
            assertTrue(exception.getMessage().contains("read"),
                    "an unreadable pom.xml must report a read failure, not a misleading 'malformed XML' message: "
                            + exception.getMessage());
        } finally {
            runIcacls(pomPath, "/remove:d", user);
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

    @Test
    void throwsWhenPomXmlIsMissing(@TempDir Path projectRoot) {
        ProjectAnalysisException exception = assertThrows(ProjectAnalysisException.class,
                () -> adapter.analyze(projectRoot));

        assertTrue(exception.getMessage().contains("pom.xml"));
    }

    @Test
    void throwsWhenPomXmlIsMalformed(@TempDir Path projectRoot) throws IOException {
        writePom(projectRoot, "<project><groupId>org.example</groupId><artifactId>oops</project>");

        ProjectAnalysisException exception = assertThrows(ProjectAnalysisException.class,
                () -> adapter.analyze(projectRoot));

        assertTrue(exception.getMessage().contains("pom.xml"));
    }

    private static void writePom(Path projectRoot, String content) throws IOException {
        Files.writeString(projectRoot.resolve("pom.xml"), content);
    }
}
