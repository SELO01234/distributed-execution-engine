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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * {@link ProjectAnalysisPort} adapter for Maven projects.
 *
 * <p>Detects a Maven project by the presence of a {@code pom.xml} file at the
 * project root, parses it with the plain JDK DOM API (no Maven-model
 * dependency is present in this project, and none is added for this
 * adapter), and derives the metadata required by downstream test discovery:
 * the declared {@code <modules>} (if any), a handful of cheaply-read POM
 * coordinates, and — best-effort — the project's declared Java version.
 *
 * <p>Per CLAUDE.md, this adapter performs pure static analysis of the project
 * directory and its POM. It never shells out to {@code mvn} and never
 * compiles or executes any code.
 */
public final class MavenProjectAnalysisAdapter implements ProjectAnalysisPort {

    private static final String BUILD_TOOL = "maven";
    private static final String POM_FILE_NAME = "pom.xml";
    private static final String JAVA_VERSION_KEY = "javaVersion";
    private static final String MAVEN_COMPILER_PLUGIN_ARTIFACT_ID = "maven-compiler-plugin";

    // Matches a value that is *entirely* a single property placeholder, e.g.
    // "${maven.compiler.release}" — deliberately anchored so a value merely
    // containing a placeholder alongside literal text (which we never expect
    // in a Java-version field) is left unresolved rather than partially
    // substituted.
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("^\\$\\{([^}]+)}$");

    // A plausible JDK major version: 1-2 digits. Deliberately permissive about
    // the upper bound (does not cap at, say, 30) since this only needs to
    // reject obvious garbage, not enumerate real JDK releases.
    private static final Pattern JDK_MAJOR_VERSION_PATTERN = Pattern.compile("^\\d{1,2}$");

    /**
     * Analyzes the Maven project rooted at {@code projectPath}.
     *
     * <p>Detection is based solely on the presence of a {@code pom.xml} file
     * directly under {@code projectPath}; the file is then parsed to collect
     * its declared modules, top-level coordinates, and (if detectable) the
     * declared Java version — see {@link #detectJavaVersion} for the
     * precedence rules and known limitations.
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
        detectJavaVersion(root).ifPresent(version -> attributes.put(JAVA_VERSION_KEY, version));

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
        return childElements(modulesElement, "module").stream()
                .map(Element::getTextContent)
                .filter(text -> text != null && !text.isBlank())
                .map(String::trim)
                .toList();
    }

    /**
     * Reads a small set of cheaply-derived, genuinely useful POM facts:
     * {@code groupId}, {@code artifactId}, {@code version}, and
     * {@code packaging}, whichever of these are present as direct children of
     * the POM's root element.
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
        for (String tag : List.of("groupId", "artifactId", "version", "packaging")) {
            putIfPresent(attributes, tag, firstChildElement(root, tag));
        }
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
     * Detects the project's declared Java language level, trying each of the
     * following sources in order and stopping at the first one that yields a
     * plausible result — this mirrors, approximately, how Maven's own
     * compiler-plugin resolution prioritizes explicit plugin configuration
     * over the {@code maven.compiler.*} property shorthand:
     *
     * <ol>
     *     <li>{@code <build><plugins><plugin>} whose {@code <artifactId>} is
     *     {@code maven-compiler-plugin} — its {@code <configuration><release>}</li>
     *     <li>the same plugin's {@code <configuration><source>} ({@code <target>}
     *     is ignored: {@code source} determines the language level actually
     *     compiled against, {@code target} only the bytecode version emitted)</li>
     *     <li>{@code <properties><maven.compiler.release>}</li>
     *     <li>{@code <properties><maven.compiler.source>}</li>
     *     <li>{@code <properties><java.version>} — a Spring-Boot-parent-POM
     *     convention rather than a Maven built-in, so this is the weakest
     *     signal and is tried last</li>
     * </ol>
     *
     * <p>A raw value that is exactly a single {@code ${token}} placeholder is
     * resolved one level against this same POM's own {@code <properties>}
     * (see {@link #resolvePlaceholder}); nested placeholders, Maven built-in
     * properties, and properties inherited from a parent POM are not
     * resolved.
     *
     * <p><strong>Known limitations</strong> (deliberate scope choices,
     * consistent with this adapter's static single-file analysis, see
     * {@link #readAttributes}): a Java version declared only in a parent
     * POM's {@code <parent>} chain is invisible; only the root {@code pom.xml}
     * is ever parsed, so a submodule that overrides the Java version itself
     * is invisible; and {@code <profiles>} are never activation-evaluated, so
     * a version declared only inside a profile is ignored.
     *
     * @return the detected, normalized JDK major version (e.g. {@code "17"}),
     * or empty if none of the above sources yielded a plausible value
     */
    private Optional<String> detectJavaVersion(Element root) {
        Element propertiesElement = firstChildElement(root, "properties");
        Map<String, String> properties = propertiesElement == null
                ? Map.of()
                : readProperties(propertiesElement);

        Element compilerPluginConfiguration = findCompilerPluginConfiguration(root);
        if (compilerPluginConfiguration != null) {
            Optional<String> release = resolvePluginValue(
                    firstChildElement(compilerPluginConfiguration, "release"), properties);
            if (release.isPresent()) {
                return release;
            }
            Optional<String> source = resolvePluginValue(
                    firstChildElement(compilerPluginConfiguration, "source"), properties);
            if (source.isPresent()) {
                return source;
            }
        }

        Optional<String> propertyRelease = resolveProperty(properties, "maven.compiler.release");
        if (propertyRelease.isPresent()) {
            return propertyRelease;
        }
        Optional<String> propertySource = resolveProperty(properties, "maven.compiler.source");
        if (propertySource.isPresent()) {
            return propertySource;
        }
        return resolveProperty(properties, "java.version");
    }

    /**
     * @return the {@code <configuration>} element of the {@code <build><plugins>}
     * entry whose {@code <artifactId>} is {@code maven-compiler-plugin}, or
     * {@code null} if there is no {@code <build>}, no {@code <plugins>}, no
     * matching plugin, or the matching plugin has no {@code <configuration>}
     */
    private static Element findCompilerPluginConfiguration(Element root) {
        Element build = firstChildElement(root, "build");
        if (build == null) {
            return null;
        }
        Element plugins = firstChildElement(build, "plugins");
        if (plugins == null) {
            return null;
        }
        for (Element plugin : childElements(plugins, "plugin")) {
            Element artifactId = firstChildElement(plugin, "artifactId");
            if (artifactId != null && MAVEN_COMPILER_PLUGIN_ARTIFACT_ID.equals(trimmedTextOrNull(artifactId))) {
                return firstChildElement(plugin, "configuration");
            }
        }
        return null;
    }

    /**
     * Resolves a candidate Java-version element read from the compiler
     * plugin's {@code <configuration>} (i.e. {@code <release>} or
     * {@code <source>}): placeholder-resolves its text against
     * {@code properties}, then normalizes and validates it.
     *
     * @return the resolved, normalized version, or empty if {@code element}
     * is {@code null}, blank, or does not survive validation
     */
    private static Optional<String> resolvePluginValue(Element element, Map<String, String> properties) {
        String text = trimmedTextOrNull(element);
        if (text == null) {
            return Optional.empty();
        }
        return normalizeAndValidate(resolvePlaceholder(text, properties));
    }

    /**
     * Resolves a candidate Java-version property read directly from
     * {@code <properties>} (i.e. {@code maven.compiler.release},
     * {@code maven.compiler.source}, or {@code java.version}): normalizes and
     * validates its raw value.
     *
     * <p>Unlike {@link #resolvePluginValue}, no placeholder resolution is
     * attempted here — a property is already the most literal source of
     * truth, so a value like {@code ${some.other.property}} would indicate an
     * unusual POM this adapter does not try to untangle.
     *
     * @return the normalized version, or empty if {@code key} is absent from
     * {@code properties} or its value does not survive validation
     */
    private static Optional<String> resolveProperty(Map<String, String> properties, String key) {
        String value = properties.get(key);
        return value == null ? Optional.empty() : normalizeAndValidate(value);
    }

    /**
     * Builds a lookup of a {@code <properties>} element's direct children,
     * keyed by tag name (e.g. {@code maven.compiler.release}) with trimmed
     * text content as the value. Children with blank or empty text are
     * omitted.
     */
    private static Map<String, String> readProperties(Element propertiesElement) {
        Map<String, String> properties = new LinkedHashMap<>();
        childElementStream(propertiesElement).forEach(child -> {
            String text = trimmedTextOrNull(child);
            if (text != null) {
                properties.put(child.getNodeName(), text);
            }
        });
        return properties;
    }

    /**
     * If {@code rawValue}, once trimmed, is <em>entirely</em> a single
     * {@code ${token}} placeholder, looks {@code token} up in
     * {@code properties} and returns its value when present. Otherwise (no
     * placeholder, or an unresolved token) returns {@code rawValue}
     * unchanged.
     *
     * <p>Resolution is single-level only: if the looked-up property value is
     * itself a placeholder, it is returned as-is rather than resolved
     * further.
     */
    private static String resolvePlaceholder(String rawValue, Map<String, String> properties) {
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(rawValue.trim());
        if (!matcher.matches()) {
            return rawValue;
        }
        String resolved = properties.get(matcher.group(1));
        return resolved != null ? resolved : rawValue;
    }

    /**
     * Normalizes a candidate Java-version string and validates that it looks
     * like a plausible JDK major version, so that garbage (e.g. an
     * unresolved placeholder, or free text) is never stored as-is.
     *
     * <p>Normalization strips the legacy {@code "1."} prefix still seen in
     * pre-Java-9-style POMs (e.g. {@code "1.8"} becomes {@code "8"}).
     *
     * @return the normalized version if it matches {@code \d{1,2}}, otherwise
     * empty
     */
    private static Optional<String> normalizeAndValidate(String rawValue) {
        String trimmed = rawValue.trim();
        String normalized = trimmed.startsWith("1.") ? trimmed.substring(2) : trimmed;
        return JDK_MAJOR_VERSION_PATTERN.matcher(normalized).matches()
                ? Optional.of(normalized)
                : Optional.empty();
    }

    /**
     * @return {@code element}'s trimmed text content, or {@code null} if
     * {@code element} is {@code null} or its text content is blank/empty
     */
    private static String trimmedTextOrNull(Element element) {
        if (element == null) {
            return null;
        }
        String text = element.getTextContent();
        return (text == null || text.isBlank()) ? null : text.trim();
    }

    /**
     * Base traversal backing {@link #childElementStream(Element, String)}
     * (and, transitively, {@link #firstChildElement}, {@link #childElements},
     * and {@link #readProperties}).
     *
     * @return every direct child element of {@code parent}, in document
     * order — unlike {@link Element#getElementsByTagName}, this does not
     * descend into nested elements
     */
    private static Stream<Element> childElementStream(Element parent) {
        NodeList children = parent.getChildNodes();
        return IntStream.range(0, children.getLength())
                .mapToObj(children::item)
                .filter(child -> child.getNodeType() == Node.ELEMENT_NODE)
                .map(Element.class::cast);
    }

    /**
     * @return every direct child element of {@code parent} named
     * {@code tagName}, in document order — unlike {@link Element#getElementsByTagName},
     * this does not descend into nested elements of the same name
     */
    private static Stream<Element> childElementStream(Element parent, String tagName) {
        return childElementStream(parent).filter(child -> tagName.equals(child.getNodeName()));
    }

    /**
     * @return the first direct child element of {@code parent} named
     * {@code tagName}, or {@code null} if none exists
     */
    private static Element firstChildElement(Element parent, String tagName) {
        return childElementStream(parent, tagName).findFirst().orElse(null);
    }

    /**
     * @return every direct child element of {@code parent} named
     * {@code tagName}, in document order — unlike {@link Element#getElementsByTagName},
     * this does not descend into nested elements of the same name
     */
    private static List<Element> childElements(Element parent, String tagName) {
        return childElementStream(parent, tagName).toList();
    }
}
