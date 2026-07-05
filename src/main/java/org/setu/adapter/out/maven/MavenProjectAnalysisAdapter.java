package org.setu.adapter.out.maven;

import org.setu.core.domain.ProjectMetadata;
import org.setu.core.domain.exception.ProjectAnalysisException;
import org.setu.core.ports.out.ProjectAnalysisPort;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link ProjectAnalysisPort} adapter for Maven projects.
 *
 * <p>Detects a Maven project by the presence of a {@code pom.xml} file at the
 * project root, parses it with the plain JDK DOM API (no Maven-model
 * dependency is present in this project, and none is added for this
 * adapter), and derives the metadata required by downstream test discovery:
 * the declared {@code <modules>} (if any) and a handful of cheaply-read POM
 * coordinates.
 *
 * <p>Per CLAUDE.md, this adapter performs pure static analysis of the project
 * directory and its POM. It never shells out to {@code mvn} and never
 * compiles or executes any code.
 */
public final class MavenProjectAnalysisAdapter implements ProjectAnalysisPort {

    private static final String BUILD_TOOL = "maven";
    private static final String POM_FILE_NAME = "pom.xml";

    /**
     * Analyzes the Maven project rooted at {@code projectPath}.
     *
     * <p>Detection is based solely on the presence of a {@code pom.xml} file
     * directly under {@code projectPath}; the file is then parsed to collect
     * its declared modules and top-level coordinates.
     *
     * @param projectPath the root directory of the project to analyze
     * @return metadata describing the detected Maven project
     * @throws ProjectAnalysisException if {@code projectPath} does not
     *                                  contain a {@code pom.xml}, or if the
     *                                  {@code pom.xml} present cannot be
     *                                  parsed as valid XML
     */
    @Override
    public ProjectMetadata analyze(Path projectPath) {
        Path pomPath = projectPath.resolve(POM_FILE_NAME);
        if (!Files.isRegularFile(pomPath)) {
            throw new ProjectAnalysisException(
                    "Not a Maven project: no " + POM_FILE_NAME + " found at " + projectPath);
        }

        Document pom = parsePom(pomPath);
        Element root = pom.getDocumentElement();
        if (!"project".equals(root.getNodeName())) {
            throw new ProjectAnalysisException(
                    POM_FILE_NAME + " at " + pomPath + " is well-formed XML but its root element is <"
                            + root.getNodeName() + ">, not <project> — this is not a valid Maven POM");
        }

        List<String> modules = readModules(root);
        Map<String, String> attributes = readAttributes(root);

        return new ProjectMetadata(projectPath, BUILD_TOOL, modules, attributes);
    }

    private Document parsePom(Path pomPath) {
        DocumentBuilder builder;
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(false);
            // A pom.xml is a trusted, locally-authored project file, but we still
            // harden the parser as a defensive baseline: a POM never legitimately
            // contains a DOCTYPE, so disallowing it outright is both stronger and
            // simpler than enumerating individual entity/DTD features — it blocks
            // XXE (file disclosure/SSRF via external entities) and inline
            // entity-expansion ("billion laughs") denial-of-service alike, since
            // neither can occur without a DOCTYPE declaration in the first place.
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            builder = factory.newDocumentBuilder();
        } catch (ParserConfigurationException e) {
            throw new ProjectAnalysisException("Failed to configure the XML parser for " + pomPath, e);
        }
        // Replace the default error handler, which prints parse errors to
        // stderr in addition to raising them; we surface the failure via
        // ProjectAnalysisException instead, so the console stays quiet.
        builder.setErrorHandler(new DefaultHandler());
        try {
            Document document = builder.parse(pomPath.toFile());
            document.getDocumentElement().normalize();
            return document;
        } catch (SAXException e) {
            throw new ProjectAnalysisException("Failed to parse " + pomPath + " as valid XML", e);
        } catch (IOException e) {
            throw new ProjectAnalysisException("Failed to read " + pomPath, e);
        }
    }

    /**
     * Reads the {@code <modules><module>...</module></modules>} list from the
     * POM's root element, if present.
     *
     * @return the declared module names, in document order; an empty list for
     * a single-module project
     */
    private List<String> readModules(Element root) {
        Element modulesElement = firstChildElement(root, "modules");
        if (modulesElement == null) {
            return List.of();
        }
        List<String> modules = new ArrayList<>();
        for (Element moduleElement : childElements(modulesElement, "module")) {
            String text = moduleElement.getTextContent();
            if (text != null && !text.isBlank()) {
                modules.add(text.trim());
            }
        }
        return modules;
    }

    /**
     * Reads a small set of cheaply-derived, genuinely useful POM facts:
     * {@code groupId}, {@code artifactId}, and {@code version}, whichever of
     * these are present as direct children of the POM's root element.
     *
     * <p>{@code groupId}/{@code version} are intentionally not resolved from a
     * parent POM's {@code <parent>} block — following that inheritance chain
     * would require resolving and fetching the parent artifact, which is
     * static analysis of more than just this file and is out of scope here.
     *
     * @return the attributes collected, keyed by their POM element name
     */
    private Map<String, String> readAttributes(Element root) {
        Map<String, String> attributes = new LinkedHashMap<>();
        putIfPresent(attributes, "groupId", firstChildElement(root, "groupId"));
        putIfPresent(attributes, "artifactId", firstChildElement(root, "artifactId"));
        putIfPresent(attributes, "version", firstChildElement(root, "version"));
        putIfPresent(attributes, "packaging", firstChildElement(root, "packaging"));
        return attributes;
    }

    private static void putIfPresent(Map<String, String> attributes, String key, Element element) {
        if (element == null) {
            return;
        }
        String text = element.getTextContent();
        if (text != null && !text.isBlank()) {
            attributes.put(key, text.trim());
        }
    }

    /**
     * @return the first direct child element of {@code parent} named
     * {@code tagName}, or {@code null} if none exists
     */
    private static Element firstChildElement(Element parent, String tagName) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.ELEMENT_NODE && tagName.equals(child.getNodeName())) {
                return (Element) child;
            }
        }
        return null;
    }

    /**
     * @return every direct child element of {@code parent} named
     * {@code tagName}, in document order — unlike {@link Element#getElementsByTagName},
     * this does not descend into nested elements of the same name
     */
    private static List<Element> childElements(Element parent, String tagName) {
        List<Element> matches = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.ELEMENT_NODE && tagName.equals(child.getNodeName())) {
                matches.add((Element) child);
            }
        }
        return matches;
    }
}
