package io.github.eyupmiduck.changelogvalidator;

import org.w3c.dom.Document;
import org.xml.sax.*;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/**
 * Parses changelog XML defensively.
 *
 * <p>A changelog is untrusted input: it can come from a released jar or from a
 * repository under review. The parser therefore rejects any {@code DOCTYPE}
 * declaration and never resolves external entities, so a crafted changelog
 * cannot read a local file, reach the network, or exhaust the process with
 * entity expansion. The validator and the linter share this parser, so the
 * policy cannot drift between them.
 */
public final class XmlDocuments {

    private XmlDocuments() {
    }

    /**
     * Parses a namespace-aware XML document with DTDs and external entities
     * disabled.
     *
     * @param documentFile the XML file
     * @return the parsed document
     * @throws IOException           if the file cannot be read or parsed, including
     *                               when it declares a {@code DOCTYPE}
     * @throws IllegalStateException if the installed JAXP implementation does not
     *                               support the required hardening features
     */
    public static Document parse(Path documentFile) throws IOException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        try {
            // Keep this feature list in step with startTagLines so the two entry
            // points share one hardening policy.
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            // Reject a DOCTYPE outright; the external-entity flags are defence in
            // depth for a parser that accepts one despite the feature.
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            try {
                factory.setXIncludeAware(false);
            } catch (UnsupportedOperationException e) {
                throw new IllegalStateException("failed to configure the XML parser", e);
            }
            factory.setExpandEntityReferences(false);
            return factory.newDocumentBuilder().parse(documentFile.toFile());
        } catch (SAXException e) {
            throw new IOException("failed to parse XML " + documentFile, e);
        } catch (IllegalArgumentException e) {
            throw new IOException("failed to configure the XML parser", e);
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException("failed to configure the XML parser", e);
        }
    }

    /**
     * Returns the start-tag position of each element, in document order. A SAX
     * parser consumes the whole start tag before invoking the callback, so line
     * and column locate the first character after the tag's closing {@code >};
     * a namespace-prefixed name is keyed by its qualified name, matching
     * {@link org.w3c.dom.Element#getTagName()}.
     *
     * @param documentFile the XML file
     * @return the start-tag positions by element name, in document order
     * @throws IOException           if the file cannot be read or parsed
     * @throws IllegalStateException if the installed JAXP implementation does not
     *                               support the required hardening features
     */
    public static Map<String, Deque<StartTag>> startTags(Path documentFile) throws IOException {
        SAXParserFactory factory = SAXParserFactory.newInstance();
        factory.setNamespaceAware(true);
        XMLReader reader = hardenedReader(factory);
        TagLineHandler handler = new TagLineHandler();
        reader.setContentHandler(handler);
        try (InputStream input = Files.newInputStream(documentFile)) {
            reader.parse(new InputSource(input));
        } catch (SAXException e) {
            throw new IOException("failed to parse XML " + documentFile, e);
        }
        return handler.tags();
    }

    /**
     * Returns the line of each element's start tag, in document order. A SAX
     * parser consumes the whole start tag before invoking the callback, so a
     * single-line tag reports its (only) line and a tag whose attributes wrap
     * over several lines reports the line of its closing {@code >}. A
     * namespace-prefixed name is keyed by its qualified name, matching
     * {@link org.w3c.dom.Element#getTagName()}.
     *
     * @param documentFile the XML file
     * @return the line numbers by element name, in document order
     * @throws IOException           if the file cannot be read or parsed
     * @throws IllegalStateException if the installed JAXP implementation does not
     *                               support the required hardening features
     */
    public static Map<String, Deque<Integer>> startTagLines(Path documentFile) throws IOException {
        Map<String, Deque<Integer>> lines = new HashMap<>();
        for (Map.Entry<String, Deque<StartTag>> entry : startTags(documentFile).entrySet()) {
            Deque<Integer> queue = new ArrayDeque<>();
            for (StartTag tag : entry.getValue()) {
                queue.add(tag.line());
            }
            lines.put(entry.getKey(), queue);
        }
        return lines;
    }

    private static XMLReader hardenedReader(SAXParserFactory factory) {
        try {
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            // Supply the qualified name for prefixed elements, matching DOM's
            // Element#getTagName().
            factory.setFeature("http://xml.org/sax/features/namespace-prefixes", true);
            SAXParser parser = factory.newSAXParser();
            parser.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            parser.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            return parser.getXMLReader();
        } catch (SAXException | ParserConfigurationException | IllegalArgumentException e) {
            throw new IllegalStateException("failed to configure the XML parser", e);
        }
    }

    /**
     * The position immediately after an element start tag.
     *
     * @param line   the one-based line of the character after the tag
     * @param column the one-based column of the character after the tag
     */
    public record StartTag(int line, int column) {
        /**
         * Validates the position is one-based.
         */
        public StartTag {
            if (line < 1 || column < 1) {
                throw new IllegalArgumentException("line and column must be one-based");
            }
        }
    }

    /**
     * Collects start-tag lines from a SAX parse.
     */
    private static final class TagLineHandler extends DefaultHandler {

        private final Map<String, Deque<StartTag>> tags = new HashMap<>();
        private Locator locator;

        @Override
        public void setDocumentLocator(Locator locator) {
            this.locator = locator;
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes attributes)
                throws SAXException {
            if (locator == null) {
                throw new SAXException("the SAX parser did not supply a locator");
            }
            String name = qName == null || qName.isEmpty() ? localName : qName;
            int line = locator.getLineNumber();
            int column = locator.getColumnNumber();
            if (line < 1 || column < 1) {
                throw new SAXException("the SAX parser did not report a one-based start position for <"
                        + name + ">");
            }
            tags.computeIfAbsent(name, ignored -> new ArrayDeque<>())
                    .add(new StartTag(line, column));
        }

        private Map<String, Deque<StartTag>> tags() {
            return tags;
        }
    }
}
