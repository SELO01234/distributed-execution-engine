package org.setu.adapter.out.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.setu.core.domain.ResourceProfile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerCatalogLoaderTest {

    // Mirrors DockerWorkerAdapter.DEFAULT_PER_WORKER_CPU_CORES / DEFAULT_PER_WORKER_MEMORY_MB
    // as literals: this package must not depend on the Docker adapter, not even in tests.
    private static final int DEFAULT_CPU_CORES = 1;
    private static final long DEFAULT_MEMORY_BYTES = 1024L * 1024 * 1024;

    private final WorkerCatalogLoader loader = new WorkerCatalogLoader();

    @Test
    void parsesAValidMultiRunnerCatalogAndResolvesItsDefaultRuntime(@TempDir Path dir) throws IOException {
        Path configFile = Files.writeString(dir.resolve("catalog.yml"), """
                runners:
                  - type: maven
                    language: java
                    runtimes:
                      - version: "21"
                        image: myharbor.com/java/jdk21-worker:1.0
                        cpu_cores: 2
                        memory: 512Mi
                        default: true
                      - version: "17"
                        image: myharbor.com/java/jdk17-worker:1.0
                        cpu_cores: 1
                        memory: 256Mi
                  - type: go
                    language: go
                    runtimes:
                      - version: "1.22"
                        image: myharbor.com/go/go1.22-worker:1.0
                        default: true
                """);

        WorkerCatalog catalog = loader.load(configFile);

        assertEquals(2, catalog.runners().size());
        Optional<WorkerCatalogLoader.ResolvedRuntime> resolved = loader.resolveDefault(catalog, "maven", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES);
        assertTrue(resolved.isPresent());
        assertEquals("myharbor.com/java/jdk21-worker:1.0", resolved.get().image());
        assertEquals(new ResourceProfile(2, 512L * 1024 * 1024), resolved.get().resourceProfile());
    }

    @Test
    void unknownTopLevelKeyDoesNotFailParsing(@TempDir Path dir) throws IOException {
        Path configFile = Files.writeString(dir.resolve("catalog.yml"), """
                runners:
                  - type: maven
                    language: java
                    runtimes:
                      - image: myharbor.com/java/jdk21-worker:1.0
                        default: true
                registry:
                  auth_env: HARBOR_REGISTRY_TOKEN
                """);

        WorkerCatalog catalog = loader.load(configFile);

        assertEquals(1, catalog.runners().size());
    }

    @Test
    void missingFileThrowsWorkerCatalogException(@TempDir Path dir) {
        Path missing = dir.resolve("does-not-exist.yml");

        assertThrows(WorkerCatalogException.class, () -> loader.load(missing));
    }

    @Test
    void malformedYamlThrowsWorkerCatalogException(@TempDir Path dir) throws IOException {
        Path configFile = Files.writeString(dir.resolve("catalog.yml"), "runners: \"not-a-list\"");

        assertThrows(WorkerCatalogException.class, () -> loader.load(configFile));
    }

    @Test
    void emptyYamlFileThrowsWorkerCatalogExceptionInsteadOfReturningNull(@TempDir Path dir) throws IOException {
        Path configFile = Files.writeString(dir.resolve("catalog.yml"), "");

        assertThrows(WorkerCatalogException.class, () -> loader.load(configFile));
    }

    @Test
    void yamlNullLiteralThrowsWorkerCatalogExceptionInsteadOfReturningNull(@TempDir Path dir) throws IOException {
        Path configFile = Files.writeString(dir.resolve("catalog.yml"), "~");

        assertThrows(WorkerCatalogException.class, () -> loader.load(configFile));
    }

    @Test
    void resolveDefaultReturnsEmptyWhenNoRunnerEntryMatches() {
        WorkerCatalog catalog = catalogWithRunner("go", List.of(runtime("1.22", "go-image", null, null, true)));

        assertTrue(loader.resolveDefault(catalog, "maven", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES).isEmpty());
    }

    @Test
    void resolveDefaultReturnsEmptyWhenTheMatchingRunnerHasNoRuntimes() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of());

        assertTrue(loader.resolveDefault(catalog, "maven", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES).isEmpty());
    }

    @Test
    void resolveDefaultTreatsTheSoleRuntimeAsDefaultWhenNoneIsMarked() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of(runtime("21", "jdk21", null, null, false)));

        Optional<WorkerCatalogLoader.ResolvedRuntime> resolved = loader.resolveDefault(catalog, "maven", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES);

        assertTrue(resolved.isPresent());
        assertEquals("jdk21", resolved.get().image());
    }

    @Test
    void resolveDefaultThrowsWhenMultipleRuntimesAreMarkedDefault() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of(
                runtime("21", "jdk21", null, null, true),
                runtime("17", "jdk17", null, null, true)));

        assertThrows(WorkerCatalogException.class, () -> loader.resolveDefault(catalog, "maven", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES));
    }

    @Test
    void resolveDefaultThrowsWhenNoRuntimeIsMarkedDefaultAndMoreThanOneExists() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of(
                runtime("21", "jdk21", null, null, false),
                runtime("17", "jdk17", null, null, false)));

        assertThrows(WorkerCatalogException.class, () -> loader.resolveDefault(catalog, "maven", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES));
    }

    @Test
    void resolveDefaultThrowsWhenTheSelectedRuntimeHasNoImage() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of(runtime("21", null, null, null, true)));

        assertThrows(WorkerCatalogException.class, () -> loader.resolveDefault(catalog, "maven", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES));
    }

    @Test
    void resolveDefaultThrowsWhenTheSelectedRuntimeHasABlankImage() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of(runtime("21", "   ", null, null, true)));

        assertThrows(WorkerCatalogException.class, () -> loader.resolveDefault(catalog, "maven", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES));
    }

    @Test
    void resolveDefaultReturnsNullResourceProfileWhenNeitherCpuNorMemoryIsGiven() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of(runtime("21", "jdk21", null, null, true)));

        Optional<WorkerCatalogLoader.ResolvedRuntime> resolved = loader.resolveDefault(catalog, "maven", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES);

        assertNull(resolved.orElseThrow().resourceProfile());
    }

    @Test
    void resolveDefaultFillsMemoryFromAdapterDefaultsWhenOnlyCpuIsGiven() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of(runtime("21", "jdk21", 3, null, true)));

        ResourceProfile resourceProfile = loader.resolveDefault(catalog, "maven", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES).orElseThrow().resourceProfile();

        assertEquals(3, resourceProfile.cpuCores());
        assertEquals(DEFAULT_MEMORY_BYTES, resourceProfile.memoryBytes());
    }

    @Test
    void resolveDefaultFillsCpuFromAdapterDefaultsWhenOnlyMemoryIsGiven() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of(runtime("21", "jdk21", null, "512Mi", true)));

        ResourceProfile resourceProfile = loader.resolveDefault(catalog, "maven", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES).orElseThrow().resourceProfile();

        assertEquals(DEFAULT_CPU_CORES, resourceProfile.cpuCores());
        assertEquals(512L * 1024 * 1024, resourceProfile.memoryBytes());
    }

    @Test
    void resolveDefaultUsesBothValuesWhenBothAreGiven() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of(runtime("21", "jdk21", 4, "1Gi", true)));

        ResourceProfile resourceProfile = loader.resolveDefault(catalog, "maven", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES).orElseThrow().resourceProfile();

        assertEquals(new ResourceProfile(4, 1024L * 1024 * 1024), resourceProfile);
    }

    @Test
    void resolveDefaultPropagatesAnInvalidMemoryQuantity() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of(runtime("21", "jdk21", null, "not-a-quantity", true)));

        assertThrows(WorkerCatalogException.class, () -> loader.resolveDefault(catalog, "maven", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES));
    }

    @Test
    void resolveForJavaVersionPrefersTheVersionMatchOverTheEntryMarkedDefault() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of(
                runtime("17", "jdk17", null, null, false),
                runtime("21", "jdk21", null, null, true)));

        Optional<WorkerCatalogLoader.ResolvedRuntime> resolved =
                loader.resolveForJavaVersion(catalog, "maven", "17", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES);

        assertTrue(resolved.isPresent());
        assertEquals("jdk17", resolved.get().image());
    }

    @Test
    void resolveForJavaVersionFallsBackToTheDefaultEntryWhenTheDetectedVersionIsNotPresent() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of(
                runtime("17", "jdk17", null, null, false),
                runtime("21", "jdk21", null, null, true)));

        Optional<WorkerCatalogLoader.ResolvedRuntime> resolved =
                loader.resolveForJavaVersion(catalog, "maven", "9", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES);

        assertTrue(resolved.isPresent());
        assertEquals("jdk21", resolved.get().image());
    }

    @Test
    void resolveForJavaVersionThrowsWhenMultipleRuntimesDeclareTheSameDetectedVersion() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of(
                runtime("17", "jdk17-a", null, null, false),
                runtime("17", "jdk17-b", null, null, false)));

        assertThrows(WorkerCatalogException.class,
                () -> loader.resolveForJavaVersion(catalog, "maven", "17", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES));
    }

    @Test
    void resolveForJavaVersionWithNullDetectedVersionMatchesResolveDefault() {
        WorkerCatalog catalog = catalogWithRunner("maven", List.of(
                runtime("17", "jdk17", null, null, false),
                runtime("21", "jdk21", null, null, true)));

        Optional<WorkerCatalogLoader.ResolvedRuntime> resolved =
                loader.resolveForJavaVersion(catalog, "maven", null, DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES);
        Optional<WorkerCatalogLoader.ResolvedRuntime> viaDefault =
                loader.resolveDefault(catalog, "maven", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES);

        assertEquals(viaDefault, resolved);
    }

    @Test
    void resolveForJavaVersionReturnsEmptyWhenNoRunnerEntryMatches() {
        WorkerCatalog catalog = catalogWithRunner("go", List.of(runtime("1.22", "go-image", null, null, true)));

        assertTrue(loader.resolveForJavaVersion(catalog, "maven", "17", DEFAULT_CPU_CORES, DEFAULT_MEMORY_BYTES).isEmpty());
    }

    @Test
    void parsesAHistoryBlockWithAllFieldsExplicit(@TempDir Path dir) throws IOException {
        Path configFile = Files.writeString(dir.resolve("catalog.yml"), """
                runners:
                  - type: maven
                    language: java
                    runtimes:
                      - image: myharbor.com/java/jdk21-worker:1.0
                        default: true
                history:
                  host: db.internal.example.com
                  port: 6543
                  database: build_runner_history
                  username: build_runner
                  password_env: CUSTOM_DB_PASSWORD_ENV
                """);

        WorkerCatalog catalog = loader.load(configFile);

        HistoryDatabaseConfig history = catalog.history();
        assertEquals("db.internal.example.com", history.host());
        assertEquals(6543, history.port());
        assertEquals("build_runner_history", history.database());
        assertEquals("build_runner", history.username());
        assertEquals("CUSTOM_DB_PASSWORD_ENV", history.passwordEnv());
    }

    @Test
    void historyBlockFillsDocumentedDefaultsWhenPortAndPasswordEnvAreOmitted(@TempDir Path dir) throws IOException {
        Path configFile = Files.writeString(dir.resolve("catalog.yml"), """
                runners:
                  - type: maven
                    language: java
                    runtimes:
                      - image: myharbor.com/java/jdk21-worker:1.0
                        default: true
                history:
                  host: db.internal.example.com
                  database: build_runner_history
                  username: build_runner
                """);

        WorkerCatalog catalog = loader.load(configFile);

        HistoryDatabaseConfig history = catalog.history();
        assertEquals(HistoryDatabaseConfig.DEFAULT_PORT, history.port());
        assertEquals(HistoryDatabaseConfig.DEFAULT_PASSWORD_ENV, history.passwordEnv());
    }

    @Test
    void catalogWithNoHistoryKeyParsesWithNullHistory(@TempDir Path dir) throws IOException {
        Path configFile = Files.writeString(dir.resolve("catalog.yml"), """
                runners:
                  - type: maven
                    language: java
                    runtimes:
                      - image: myharbor.com/java/jdk21-worker:1.0
                        default: true
                """);

        WorkerCatalog catalog = loader.load(configFile);

        assertNull(catalog.history());
    }

    private static WorkerCatalog catalogWithRunner(String type, List<RuntimeCatalogEntry> runtimes) {
        return new WorkerCatalog(List.of(new RunnerCatalogEntry(type, type, runtimes)), null);
    }

    private static RuntimeCatalogEntry runtime(String version, String image, Integer cpuCores, String memory, boolean isDefault) {
        return new RuntimeCatalogEntry(version, image, cpuCores, memory, isDefault);
    }
}
