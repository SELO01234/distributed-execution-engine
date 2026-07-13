package org.setu.adapter.out.docker;

import org.setu.core.domain.FailureDetail;
import org.setu.core.domain.TestResult;
import org.setu.core.domain.TestUnitId;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Reads a single test class's Surefire XML report into one {@link TestResult}
 * per {@code <testcase>} element, recovering the true per-method pass/fail/skip
 * outcomes that {@link DockerWorkerAdapter} otherwise has no way to determine
 * from a container's exit code alone.
 *
 * <p>Surefire writes this report to the working directory the {@code mvn}
 * process ran in — {@code /workspace/project/target/surefire-reports} inside
 * the container — which is backed by a dedicated, per-worker host temp
 * directory bind-mounted read-write over the container's {@code target/}
 * directory (see {@code DockerWorkerAdapter#createContainer}), not the shared
 * (and now read-only) project source bind mount. That per-worker directory is
 * still transparently readable from the host once the container exits — the
 * same conclusion as before this per-worker isolation existed, just for a
 * different reason — so no Docker-specific file extraction (e.g.
 * {@code docker cp}) is needed here either.
 */
final class SurefireReportReader {

    private SurefireReportReader() {
    }

    /**
     * @param workerTargetDir the worker's per-worker host temp directory
     *                        bind-mounted over the container's {@code
     *                        target/} directory (the same path passed to
     *                        {@link WorkerBatchResultAssembler#buildResult}) —
     *                        not the project root, since Surefire reports
     *                        live under that worker's own isolated
     *                        {@code target/}, not the shared project source
     * @param className       the fully-qualified test class whose report to
     *                        read
     * @return one {@link TestResult} per {@code <testcase>} found in
     * {@code className}'s report, or empty if no report exists for that class
     * at all (e.g. it never ran because of an earlier compile failure, or the
     * XML could not be parsed) — callers are expected to fall back to a
     * synthesized, class-level result in that case
     */
    static Optional<List<TestResult>> read(Path workerTargetDir, String className) {
        Path reportFile = workerTargetDir.resolve("surefire-reports/TEST-" + className + ".xml");
        if (!Files.isRegularFile(reportFile)) {
            return Optional.empty();
        }
        try {
            Document document = parse(reportFile);
            return Optional.of(parseTestCases(document, className));
        } catch (SAXException | IOException | ParserConfigurationException e) {
            // A malformed or partially-written report (e.g. the process was
            // killed mid-write) should not fail the whole batch — the caller
            // falls back to a class-level synthesized result instead.
            return Optional.empty();
        }
    }

    private static List<TestResult> parseTestCases(Document document, String className) {
        List<TestResult> results = new ArrayList<>();
        NodeList testCases = document.getElementsByTagName("testcase");
        for (int i = 0; i < testCases.getLength(); i++) {
            Element testCase = (Element) testCases.item(i);
            String methodName = testCase.getAttribute("name");
            TestUnitId unitId = new TestUnitId(className + "#" + methodName);
            Duration duration = parseDurationSeconds(testCase.getAttribute("time"));

            Element failureOrError = firstChildElement(testCase, "failure", "error");
            if (failureOrError != null) {
                results.add(TestResult.failed(unitId, duration, toFailureDetail(failureOrError)));
                continue;
            }
            if (firstChildElement(testCase, "skipped") != null) {
                results.add(TestResult.skipped(unitId));
                continue;
            }
            results.add(TestResult.passed(unitId, duration));
        }
        return results;
    }

    private static FailureDetail toFailureDetail(Element failureOrError) {
        String type = failureOrError.getAttribute("type");
        String message = failureOrError.getAttribute("message");
        if (message.isBlank()) {
            message = type.isBlank() ? failureOrError.getNodeName() : type;
        }
        String stackTrace = failureOrError.getTextContent();
        return new FailureDetail(type.isBlank() ? null : type, message, stackTrace.isBlank() ? null : stackTrace);
    }

    private static Duration parseDurationSeconds(String seconds) {
        if (seconds == null || seconds.isBlank()) {
            return Duration.ZERO;
        }
        try {
            return Duration.ofNanos(Math.round(Double.parseDouble(seconds) * 1_000_000_000L));
        } catch (NumberFormatException e) {
            return Duration.ZERO;
        }
    }

    private static Element firstChildElement(Element parent, String... tagNames) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() != Node.ELEMENT_NODE) {
                continue;
            }
            for (String tagName : tagNames) {
                if (tagName.equals(child.getNodeName())) {
                    return (Element) child;
                }
            }
        }
        return null;
    }

    private static Document parse(Path reportFile) throws SAXException, IOException, ParserConfigurationException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        // Surefire's own output is trusted, but hardened the same way
        // MavenProjectAnalysisAdapter hardens POM parsing, as a defensive
        // baseline against XXE/entity-expansion regardless of provenance.
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        DocumentBuilder builder = factory.newDocumentBuilder();
        builder.setErrorHandler(new DefaultHandler());
        Document document = builder.parse(reportFile.toFile());
        document.getDocumentElement().normalize();
        return document;
    }
}
