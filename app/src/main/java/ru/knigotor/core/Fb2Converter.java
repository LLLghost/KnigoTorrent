package ru.knigotor.core;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.XMLReader;
import org.xml.sax.ext.DefaultHandler2;

import java.io.BufferedInputStream;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;

public final class Fb2Converter {
    private static final long MAX_BYTES = 32L * 1024 * 1024;
    private static final int MAX_NODES = 150_000;
    private static final int MAX_DEPTH = 100;
    private static final int ENCODING_PROBE = 4096;
    private static final Pattern XML_ENCODING =
            Pattern.compile("\\bencoding\\s*=\\s*(['\"])([A-Za-z][A-Za-z0-9._-]*)\\1");
    private static final Pattern BASE64_WHITESPACE = Pattern.compile("[\\t\\r\\n ]");
    private static final Pattern TEXT_WHITESPACE = Pattern.compile("[\\t\\r\\n ]+");
    private static final Pattern LANGUAGE_TAG = Pattern.compile("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*");
    private static final String XML = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n";
    private static final String EPUB_TYPE = "application/epub+zip";
    private static final String XHTML = "application/xhtml+xml";
    private static final String CSS =
            "body{line-height:1.45}h1,h2,h3,h4,h5,h6{line-height:1.2}" +
            "p{margin:.45em 0}img{max-width:100%;height:auto}" +
            "figure{margin:1em 0;text-align:center}.cover{text-align:center}" +
            ".empty{min-height:1em}.poem{margin:.8em 5%}.stanza{margin:.6em 0}" +
            ".verse{margin:0 0 0 1.5em;text-indent:-1.5em}.attribution{text-align:end}" +
            "blockquote{margin:.8em 7%}table{border-collapse:collapse}" +
            "th,td{padding:.3em;border:1px solid}";

    private Fb2Converter() {}

    public static void toEpub(File input, OutputStream output) throws IOException {
        toEpub(input, output, null);
    }

    public static void toEpub(File input, OutputStream output, String titleOverride) throws IOException {
        Book book = readBook(input);
        String title = displayTitle(book, titleOverride);
        final String coverName = fragment(book.metadata.child("coverpage").child("image").attr("href"));
        Map<String, Picture> pictures = readPictures(book.root, coverName);
        Picture cover = pictures.get(coverName);
        Layout layout = new Layout(book.bodies);

        // Closing the ZIP releases its deflater while leaving the caller's output stream open.
        OutputStream borrowedOutput = new FilterOutputStream(output) {
            @Override public void write(byte[] data, int offset, int length) throws IOException {
                out.write(data, offset, length);
            }

            @Override public void close() throws IOException {
                flush();
            }
        };
        try (ZipOutputStream zip = new ZipOutputStream(borrowedOutput)) {
            writeMimeType(zip);
            writeEntry(zip, "META-INF/container.xml", XML +
                    "<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">" +
                    "<rootfiles><rootfile full-path=\"EPUB/package.opf\" " +
                    "media-type=\"application/oebps-package+xml\"/></rootfiles></container>");
            writeEntry(zip, "EPUB/package.opf", packageXml(book, title, layout, pictures, cover));
            writeEntry(zip, "EPUB/style.css", CSS);
            writeEntry(zip, "EPUB/nav.xhtml", navigationXml(book.language, layout));
            if (cover != null) {
                StringBuilder page = startPage("Обложка", book.language);
                page.append("<section class=\"cover\" epub:type=\"cover\"><img src=\"")
                        .append(cover.path).append("\" alt=\"").append(escape(title))
                        .append("\"/></section>");
                writeEntry(zip, "EPUB/cover.xhtml", endPage(page));
            }
            for (Page page : layout.pages) {
                StringBuilder document = startPage(page.title, book.language);
                for (Node node : page.nodes) {
                    writeNode(document, node, page, layout, pictures, 1);
                }
                writeEntry(zip, "EPUB/" + page.path, endPage(document));
            }
            for (Picture picture : pictures.values()) {
                writeEntry(zip, "EPUB/" + picture.path, picture.data);
            }
        }
    }

    public static void toText(File input, OutputStream output) throws IOException {
        toText(input, output, null);
    }

    public static void toText(File input, OutputStream output, String titleOverride) throws IOException {
        Book book = readBook(input);
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8));
        writer.write(displayTitle(book, titleOverride));
        writer.newLine();
        if (!book.authors.isEmpty()) {
            writer.write(String.join(", ", book.authors));
            writer.newLine();
        }
        writer.newLine();
        for (Node body : book.bodies) {
            String bodyLabel = bodyLabel(body.attr("name"));
            if (!bodyLabel.isEmpty()) {
                writer.write(bodyLabel);
                writer.write("\n\n");
            }
            writeText(body, writer);
        }
        writer.flush();
    }

    private static String displayTitle(Book book, String titleOverride) {
        String title = titleOverride == null ? "" : titleOverride.trim();
        return title.isEmpty() ? book.title : title;
    }

    private static Book readBook(File input) throws IOException {
        if (input.length() > MAX_BYTES) {
            throw new IOException("Конвертер принимает FB2 размером до 32 МиБ");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (BufferedInputStream in = new BufferedInputStream(
                    new DigestInputStream(new FileInputStream(input), digest))) {
                return readXml(in, digest);
            }
        } catch (ParserConfigurationException | SAXException | NoSuchAlgorithmException e) {
            throw new IOException("Не удалось прочитать FB2" + (e.getMessage() == null ? "" : ". " + e.getMessage()), e);
        } catch (CharacterCodingException e) {
            throw new IOException("Некорректная кодировка текста FB2", e);
        }
    }

    private static Book readXml(BufferedInputStream in, MessageDigest digest)
            throws IOException, ParserConfigurationException, SAXException {
        SAXParserFactory factory = SAXParserFactory.newInstance();
        factory.setNamespaceAware(true);
        XMLReader xml = factory.newSAXParser().getXMLReader();
        TreeHandler handler = new TreeHandler();
        xml.setContentHandler(handler);
        xml.setErrorHandler(handler);
        xml.setEntityResolver(handler);
        // Both the Android Expat reader and the JDK SAX reader report DTDs here.
        xml.setProperty("http://xml.org/sax/properties/lexical-handler", handler);
        try (Reader reader = xmlCharacters(in)) {
            xml.parse(new InputSource(reader));
        }
        if (handler.root == null || !"FictionBook".equals(handler.root.name)) {
            throw new IOException("Файл не содержит документ FictionBook");
        }
        Book book = new Book(handler.root, "urn:uuid:" + UUID.nameUUIDFromBytes(digest.digest()));
        if (book.bodies.isEmpty()) {
            throw new IOException("В FB2 отсутствует текст книги");
        }
        return book;
    }

    static Reader xmlCharacters(BufferedInputStream input) throws IOException {
        input.mark(ENCODING_PROBE);
        byte[] sample = new byte[ENCODING_PROBE];
        int count = 0;
        while (count < sample.length) {
            int read = input.read(sample, count, sample.length - count);
            if (read < 0) break;
            count += read;
        }
        input.reset();
        String charset = "UTF-8";
        int bomLength = 0;
        if (startsWith(sample, count, 0x00, 0x00, 0xFE, 0xFF)) {
            charset = "UTF-32BE";
            bomLength = 4;
        } else if (startsWith(sample, count, 0xFF, 0xFE, 0x00, 0x00)) {
            charset = "UTF-32LE";
            bomLength = 4;
        } else if (startsWith(sample, count, 0xEF, 0xBB, 0xBF)) {
            bomLength = 3;
        } else if (startsWith(sample, count, 0xFE, 0xFF)) {
            charset = "UTF-16BE";
            bomLength = 2;
        } else if (startsWith(sample, count, 0xFF, 0xFE)) {
            charset = "UTF-16LE";
            bomLength = 2;
        } else if (startsWith(sample, count, 0, 0, 0, '<')) {
            charset = "UTF-32BE";
        } else if (startsWith(sample, count, '<', 0, 0, 0)) {
            charset = "UTF-32LE";
        } else if (startsWith(sample, count, 0, '<', 0)) {
            charset = "UTF-16BE";
        } else if (startsWith(sample, count, '<', 0)) {
            charset = "UTF-16LE";
        } else {
            String declaration = new String(sample, 0, count, StandardCharsets.ISO_8859_1);
            int finish = declaration.indexOf("?>");
            if (declaration.startsWith("<?xml") && finish > 5 &&
                    Character.isWhitespace(declaration.charAt(5))) {
                Matcher encoding = XML_ENCODING.matcher(declaration.substring(5, finish));
                if (encoding.find()) charset = encoding.group(2);
            }
        }
        for (int i = 0; i < bomLength; i++) input.read();
        try {
            return new InputStreamReader(input, Charset.forName(charset).newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT));
        } catch (IllegalArgumentException e) {
            throw new IOException("Неподдерживаемая кодировка FB2 " + charset, e);
        }
    }

    private static boolean startsWith(byte[] data, int length, int... signature) {
        if (length < signature.length) return false;
        for (int i = 0; i < signature.length; i++) {
            if ((data[i] & 0xff) != signature[i]) return false;
        }
        return true;
    }

    private static class TreeHandler extends DefaultHandler2 {
        final Deque<Node> scope = new ArrayDeque<>();
        Node root;
        int nodes;

        @Override public void startDTD(String name, String publicId, String systemId) throws SAXException {
            throw new SAXException("Объявления DTD в FB2 запрещены");
        }

        @Override public InputSource resolveEntity(String publicId, String systemId)
                throws SAXException {
            throw new SAXException("Внешние XML-ресурсы в FB2 запрещены");
        }

        @Override public InputSource resolveEntity(String name, String publicId, String baseUri, String systemId)
                throws SAXException {
            return resolveEntity(publicId, systemId);
        }

        @Override public void startElement(String uri, String localName, String qualifiedName, Attributes attrs)
                throws SAXException {
            if (scope.size() >= MAX_DEPTH || ++nodes > MAX_NODES) {
                throw new SAXException("Слишком сложная структура FB2");
            }
            if (Thread.currentThread().isInterrupted()) throw new SAXException("Конвертация отменена");
            Node node = new Node(localName);
            if (attrs.getLength() > 0) {
                node.attributes = new HashMap<>();
                for (int i = 0; i < attrs.getLength(); i++) {
                    String namespace = attrs.getURI(i);
                    String key = attrs.getLocalName(i);
                    if (namespace.isEmpty() || "http://www.w3.org/1999/xlink".equals(namespace)) {
                        node.attributes.put(key, attrs.getValue(i));
                    }
                }
            }
            if (scope.isEmpty()) root = node;
            else scope.peek().parts.add(node);
            scope.push(node);
        }

        @Override public void endElement(String uri, String localName, String qualifiedName) {
            scope.pop();
        }

        @Override public void characters(char[] chars, int offset, int length) {
            if (length == 0 || scope.isEmpty()) return;
            List<Object> parts = scope.peek().parts;
            int last = parts.size() - 1;
            if (last >= 0 && parts.get(last) instanceof StringBuilder) {
                ((StringBuilder) parts.get(last)).append(chars, offset, length);
            } else {
                parts.add(new StringBuilder().append(chars, offset, length));
            }
        }

        @Override public void error(SAXParseException error) throws SAXException {
            throw error;
        }

        @Override public void fatalError(SAXParseException error) throws SAXException {
            throw error;
        }
    }

    private static final class Node {
        static final Node ABSENT = new Node("");
        final String name;
        final List<Object> parts = new ArrayList<>();
        Map<String, String> attributes = Collections.emptyMap();

        Node(String name) {
            this.name = name;
        }

        String attr(String name) {
            return attributes.getOrDefault(name, "");
        }

        Node child(String name) {
            for (Object part : parts) {
                if (part instanceof Node && name.equals(((Node) part).name)) return (Node) part;
            }
            return ABSENT;
        }

        List<Node> children(String name) {
            List<Node> out = new ArrayList<>();
            for (Object part : parts) {
                if (part instanceof Node && name.equals(((Node) part).name)) out.add((Node) part);
            }
            return out;
        }
    }

    private static final class Book {
        final Node root;
        final Node metadata;
        final List<Node> bodies;
        final String id;
        final String title;
        final String language;
        final List<String> authors = new ArrayList<>();

        Book(Node root, String id) {
            this.root = root;
            this.id = id;
            metadata = root.child("description").child("title-info");
            bodies = root.children("body");
            String label = plain(metadata.child("book-title"));
            title = label.isEmpty() ? "Без названия" : label;
            String lang = plain(metadata.child("lang")).replace('_', '-');
            language = LANGUAGE_TAG.matcher(lang).matches() ? lang : "und";
            for (Node author : metadata.children("author")) {
                List<String> pieces = new ArrayList<>();
                for (String name : new String[]{"first-name", "middle-name", "last-name"}) {
                    String part = plain(author.child(name));
                    if (!part.isEmpty()) pieces.add(part);
                }
                String creator = pieces.isEmpty() ? plain(author.child("nickname")) : String.join(" ", pieces);
                if (!creator.isEmpty()) authors.add(creator);
            }
        }
    }

    private static Map<String, Picture> readPictures(Node root, String cover) {
        Map<String, Picture> pictures = new LinkedHashMap<>();
        for (Node binary : root.children("binary")) {
            String sourceId = binary.attr("id");
            if (sourceId.isEmpty() || pictures.containsKey(sourceId)) continue;
            StringBuilder encoded = new StringBuilder();
            appendPlain(encoded, binary);
            byte[] data;
            try {
                data = Base64.getDecoder().decode(BASE64_WHITESPACE.matcher(encoded).replaceAll(""));
            } catch (IllegalArgumentException ignored) {
                continue;
            }
            String mime;
            String extension;
            if (startsWith(data, data.length, 0xff, 0xd8, 0xff)) {
                mime = "image/jpeg";
                extension = ".jpg";
            } else if (startsWith(data, data.length, 0x89, 'P', 'N', 'G', 13, 10, 26, 10)) {
                mime = "image/png";
                extension = ".png";
            } else if (startsWith(data, data.length, 'G', 'I', 'F', '8')) {
                mime = "image/gif";
                extension = ".gif";
            } else {
                continue;
            }
            String label = "img" + (pictures.size() + 1);
            pictures.put(sourceId, new Picture(label, "images/" + label + extension, mime,
                    data, sourceId.equals(cover)));
        }
        return pictures;
    }

    private static final class Picture {
        final String id;
        final String path;
        final String mediaType;
        final byte[] data;
        final boolean cover;

        Picture(String id, String path, String mediaType, byte[] data, boolean cover) {
            this.id = id;
            this.path = path;
            this.mediaType = mediaType;
            this.data = data;
            this.cover = cover;
        }
    }

    private static String bodyLabel(String name) {
        String normalized = name.toLowerCase(Locale.ROOT);
        if ("notes".equals(normalized)) return "Примечания";
        if ("comments".equals(normalized)) return "Комментарии";
        return name;
    }

    private static final class Page {
        final String id;
        final String path;
        final String title;
        final List<Node> nodes;

        Page(int count, String title, List<Node> nodes) {
            id = "page" + count;
            path = id + ".xhtml";
            this.title = title;
            this.nodes = nodes;
        }
    }

    private static final class Layout {
        final List<Page> pages = new ArrayList<>();
        final Map<Node, String> anchors = new IdentityHashMap<>();
        final Map<String, String> links = new HashMap<>();

        Layout(List<Node> bodies) {
            int sections = 0;
            for (Node body : bodies) {
                String label = bodyLabel(body.attr("name"));
                String bodyTitle = plain(body.child("title"));
                List<Node> opening = new ArrayList<>();
                for (Object part : body.parts) {
                    if (!(part instanceof Node)) continue;
                    Node node = (Node) part;
                    if ("section".equals(node.name)) {
                        appendOpening(opening, label, bodyTitle);
                        String title = plain(node.child("title"));
                        sections++;
                        addPage(title.isEmpty() ? (label.isEmpty() ? "Раздел " + sections : label) : title,
                                Collections.singletonList(node));
                    } else {
                        opening.add(node);
                    }
                }
                appendOpening(opening, label, bodyTitle);
            }
            if (pages.isEmpty()) addPage("Текст книги", Collections.emptyList());
        }

        private void appendOpening(List<Node> opening, String label, String bodyTitle) {
            if (!opening.isEmpty()) {
                String name = bodyTitle.isEmpty() ? label : bodyTitle;
                addPage(name.isEmpty() ? "Вступление" : name, new ArrayList<>(opening));
                opening.clear();
            }
        }

        private void addPage(String title, List<Node> nodes) {
            Page page = new Page(pages.size() + 1, title, nodes);
            pages.add(page);
            for (Node node : nodes) indexAnchors(node, page.path);
        }

        private void indexAnchors(Node node, String path) {
            String id = node.attr("id");
            if (!id.isEmpty() || "section".equals(node.name)) {
                String anchor = "a" + (anchors.size() + 1);
                anchors.put(node, anchor);
                if (!id.isEmpty()) links.putIfAbsent(id, path + "#" + anchor);
            }
            for (Object part : node.parts) {
                if (part instanceof Node) indexAnchors((Node) part, path);
            }
        }
    }

    private static String packageXml(Book book, String title, Layout layout, Map<String, Picture> pictures,
                                     Picture cover) {
        StringBuilder xml = new StringBuilder(XML);
        xml.append("<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"pub-id\">")
                .append("<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:identifier id=\"pub-id\">")
                .append(escape(book.id)).append("</dc:identifier><dc:title>").append(escape(title))
                .append("</dc:title><dc:language>").append(escape(book.language)).append("</dc:language>");
        for (String author : book.authors) {
            xml.append("<dc:creator>").append(escape(author)).append("</dc:creator>");
        }
        String description = plain(book.metadata.child("annotation"));
        if (!description.isEmpty()) {
            xml.append("<dc:description>").append(escape(description)).append("</dc:description>");
        }
        for (Node genre : book.metadata.children("genre")) {
            String name = plain(genre);
            if (!name.isEmpty()) xml.append("<dc:subject>").append(escape(name)).append("</dc:subject>");
        }
        Node sequence = book.metadata.child("sequence");
        String series = sequence.attr("name");
        if (!series.isEmpty()) {
            xml.append("<meta property=\"belongs-to-collection\" id=\"series\">")
                    .append(escape(series)).append("</meta>")
                    .append("<meta refines=\"#series\" property=\"collection-type\">series</meta>");
            String number = sequence.attr("number");
            if (number.matches("[0-9]+(\\.[0-9]+)?")) {
                xml.append("<meta refines=\"#series\" property=\"group-position\">")
                        .append(number).append("</meta>");
            }
        }
        xml.append("<meta property=\"dcterms:modified\">")
                .append(Instant.now().truncatedTo(ChronoUnit.SECONDS))
                .append("</meta>");
        if (cover != null) xml.append("<meta name=\"cover\" content=\"").append(cover.id).append("\"/>");
        xml.append("</metadata><manifest>");
        appendItem(xml, "nav", "nav.xhtml", XHTML, "nav");
        appendItem(xml, "css", "style.css", "text/css", "");
        if (cover != null) appendItem(xml, "cover", "cover.xhtml", XHTML, "");
        for (Page page : layout.pages) appendItem(xml, page.id, page.path, XHTML, "");
        for (Picture picture : pictures.values()) {
            appendItem(xml, picture.id, picture.path, picture.mediaType, picture.cover ? "cover-image" : "");
        }
        xml.append("</manifest><spine>");
        if (cover != null) xml.append("<itemref idref=\"cover\"/>");
        for (Page page : layout.pages) xml.append("<itemref idref=\"").append(page.id).append("\"/>");
        return xml.append("</spine></package>").toString();
    }

    private static void appendItem(StringBuilder xml, String id, String path, String media, String properties) {
        xml.append("<item id=\"").append(id).append("\" href=\"").append(path)
                .append("\" media-type=\"").append(media).append('"');
        if (!properties.isEmpty()) xml.append(" properties=\"").append(properties).append('"');
        xml.append("/>");
    }

    private static String navigationXml(String lang, Layout layout) {
        StringBuilder out = startPage("Оглавление", lang);
        out.append("<nav epub:type=\"toc\" id=\"toc\"><h1>Оглавление</h1><ol>");
        for (Page page : layout.pages) {
            out.append("<li><a href=\"").append(page.path).append("\">")
                    .append(escape(page.title)).append("</a>");
            if (page.nodes.size() == 1 && "section".equals(page.nodes.get(0).name)) {
                appendSubsections(out, page.nodes.get(0), page, layout);
            }
            out.append("</li>");
        }
        out.append("</ol></nav>");
        return endPage(out);
    }

    private static void appendSubsections(StringBuilder out, Node parent, Page page, Layout layout) {
        boolean hasEntries = false;
        for (Node node : parent.children("section")) {
            String label = plain(node.child("title"));
            if (label.isEmpty() && node.children("section").isEmpty()) continue;
            if (!hasEntries) {
                out.append("<ol>");
                hasEntries = true;
            }
            out.append("<li><a href=\"").append(page.path).append('#').append(layout.anchors.get(node))
                    .append("\">").append(escape(label.isEmpty() ? "Подраздел" : label)).append("</a>");
            appendSubsections(out, node, page, layout);
            out.append("</li>");
        }
        if (hasEntries) out.append("</ol>");
    }

    private static StringBuilder startPage(String title, String lang) {
        return new StringBuilder(XML)
                .append("<html xmlns=\"http://www.w3.org/1999/xhtml\" xmlns:epub=\"http://www.idpf.org/2007/ops\"")
                .append(" lang=\"").append(escape(lang)).append("\" xml:lang=\"").append(escape(lang))
                .append("\"><head><title>").append(escape(title))
                .append("</title><link rel=\"stylesheet\" type=\"text/css\" href=\"style.css\"/></head><body>");
    }

    private static String endPage(StringBuilder out) {
        return out.append("</body></html>").toString();
    }

    private static void writeNode(StringBuilder out, Node node, Page page, Layout layout, Map<String, Picture> images,
                                  int heading) {
        String anchor = layout.anchors.get(node);
        switch (node.name) {
            case "section":
                startTag(out, "section", anchor, "");
                for (Object part : node.parts) {
                    if (part instanceof Node) {
                        Node child = (Node) part;
                        writeNode(out, child, page, layout, images,
                                "section".equals(child.name) ? Math.min(heading + 1, 6) : heading);
                    }
                }
                out.append("</section>");
                return;
            case "title":
                writeHeading(out, node, page, layout, images, heading);
                return;
            case "image":
                Picture picture = images.get(fragment(node.attr("href")));
                if (picture != null) {
                    out.append("<img src=\"").append(picture.path).append("\" alt=\"")
                            .append(escape(node.attr("alt"))).append('"');
                    appendAnchor(out, anchor);
                    out.append("/>");
                } else if (anchor != null) {
                    out.append("<span");
                    appendAnchor(out, anchor);
                    out.append("></span>");
                }
                return;
            case "empty-line":
                out.append("<div class=\"empty\"");
                appendAnchor(out, anchor);
                out.append("></div>");
                return;
            case "a":
                String target = node.attr("href").trim();
                String href = layout.links.get(fragment(target));
                if (href == null && isWebLink(target)) href = target;
                if (href != null) {
                    out.append("<a href=\"").append(escape(href)).append('"');
                    appendAnchor(out, anchor);
                    out.append('>');
                    writeParts(out, node, page, layout, images, heading);
                    out.append("</a>");
                } else {
                    writeTagged(out, "span", anchor, "", node, page, layout, images, heading);
                }
                return;
            default:
                break;
        }
        String tag;
        String style = "";
        switch (node.name) {
            case "subtitle": tag = "h" + Math.min(heading + 1, 6); break;
            case "text-author": tag = "p"; style = "attribution"; break;
            case "p": tag = "p"; break;
            case "v": tag = "p"; style = "verse"; break;
            case "stanza": tag = "div"; style = "stanza"; break;
            case "poem": tag = "div"; style = "poem"; break;
            case "cite":
            case "epigraph": tag = "blockquote"; break;
            case "emphasis": tag = "em"; break;
            case "strikethrough": tag = "s"; break;
            case "style": tag = "span"; break;
            case "strong":
            case "sub":
            case "sup":
            case "code":
            case "table":
            case "tr":
            case "td":
            case "th": tag = node.name; break;
            case "annotation": tag = "div"; break;
            default:
                if (anchor != null) writeTagged(out, "span", anchor, "", node, page, layout, images, heading);
                else writeParts(out, node, page, layout, images, heading);
                return;
        }
        writeTagged(out, tag, anchor, style, node, page, layout, images, heading);
    }

    private static void writeHeading(StringBuilder out, Node node, Page page, Layout layout,
                                     Map<String, Picture> images, int heading) {
        String tag = "h" + heading;
        startTag(out, tag, layout.anchors.get(node), "");
        List<Node> lines = node.children("p");
        if (lines.isEmpty()) {
            writeParts(out, node, page, layout, images, heading);
        } else {
            for (int i = 0; i < lines.size(); i++) {
                if (i != 0) out.append("<br/>");
                Node line = lines.get(i);
                if (layout.anchors.containsKey(line)) {
                    writeTagged(out, "span", layout.anchors.get(line), "", line, page, layout, images, heading);
                } else writeParts(out, line, page, layout, images, heading);
            }
        }
        out.append("</").append(tag).append('>');
    }

    private static void writeTagged(StringBuilder out, String tag, String anchor, String style, Node node,
                                    Page page, Layout layout, Map<String, Picture> images, int heading) {
        out.append('<').append(tag);
        appendAnchor(out, anchor);
        if (!style.isEmpty()) out.append(" class=\"").append(style).append('"');
        if ("td".equals(tag) || "th".equals(tag)) {
            appendSpan(out, node, "colspan");
            appendSpan(out, node, "rowspan");
        }
        out.append('>');
        writeParts(out, node, page, layout, images, heading);
        out.append("</").append(tag).append('>');
    }

    private static void appendSpan(StringBuilder out, Node node, String name) {
        String value = node.attr(name);
        if (value.matches("[1-9][0-9]{0,2}")) {
            out.append(' ').append(name).append("=\"").append(value).append('"');
        }
    }

    private static void writeParts(StringBuilder out, Node node, Page page, Layout layout,
                                   Map<String, Picture> images, int heading) {
        for (Object part : node.parts) {
            if (part instanceof Node) writeNode(out, (Node) part, page, layout, images, heading);
            else appendEscaped(out, (CharSequence) part);
        }
    }

    private static void startTag(StringBuilder out, String tag, String anchor, String style) {
        out.append('<').append(tag);
        appendAnchor(out, anchor);
        if (!style.isEmpty()) out.append(" class=\"").append(style).append('"');
        out.append('>');
    }

    private static void appendAnchor(StringBuilder out, String anchor) {
        if (anchor != null) out.append(" id=\"").append(anchor).append('"');
    }

    private static boolean isWebLink(String destination) {
        return destination.regionMatches(true, 0, "https://", 0, 8) ||
                destination.regionMatches(true, 0, "http://", 0, 7);
    }

    private static String fragment(String link) {
        return link.startsWith("#") ? link.substring(1) : "";
    }

    private static String escape(CharSequence text) {
        StringBuilder output = new StringBuilder(text.length());
        appendEscaped(output, text);
        return output.toString();
    }

    private static void appendEscaped(StringBuilder output, CharSequence text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            switch (ch) {
                case '&': output.append("&amp;"); break;
                case '<': output.append("&lt;"); break;
                case '>': output.append("&gt;"); break;
                case '"': output.append("&quot;"); break;
                default: output.append(ch);
            }
        }
    }

    private static String plain(Node node) {
        StringBuilder flat = new StringBuilder();
        appendPlain(flat, node);
        return TEXT_WHITESPACE.matcher(flat).replaceAll(" ").trim();
    }

    private static void appendPlain(StringBuilder flat, Node node) {
        for (Object part : node.parts) {
            if (part instanceof Node) {
                Node child = (Node) part;
                appendPlain(flat, child);
                if ("p".equals(child.name) || "v".equals(child.name)) flat.append(' ');
            } else {
                flat.append((CharSequence) part);
            }
        }
    }

    private static void writeText(Node node, BufferedWriter out) throws IOException {
        switch (node.name) {
            case "v":
                out.write(plain(node));
                out.write('\n');
                return;
            case "p":
            case "subtitle":
            case "text-author":
            case "tr":
                String line = "tr".equals(node.name) ? tableLine(node) : plain(node);
                if (!line.isEmpty()) {
                    out.write(line);
                    out.write("\n\n");
                }
                return;
            case "empty-line":
                out.write('\n');
                return;
            default:
                break;
        }
        for (Object part : node.parts) {
            if (part instanceof Node) writeText((Node) part, out);
        }
        if ("stanza".equals(node.name)) out.write('\n');
    }

    private static String tableLine(Node row) {
        List<String> cells = new ArrayList<>();
        for (Object part : row.parts) {
            if (part instanceof Node) {
                Node cell = (Node) part;
                if ("td".equals(cell.name) || "th".equals(cell.name)) cells.add(plain(cell));
            }
        }
        return String.join("\t", cells);
    }

    private static void writeMimeType(ZipOutputStream zip) throws IOException {
        byte[] mediaType = EPUB_TYPE.getBytes(StandardCharsets.US_ASCII);
        CRC32 crc = new CRC32();
        crc.update(mediaType);
        ZipEntry entry = new ZipEntry("mimetype");
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(mediaType.length);
        entry.setCompressedSize(mediaType.length);
        entry.setCrc(crc.getValue());
        zip.putNextEntry(entry);
        zip.write(mediaType);
        zip.closeEntry();
    }

    private static void writeEntry(ZipOutputStream zip, String path, String text) throws IOException {
        writeEntry(zip, path, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeEntry(ZipOutputStream zip, String path, byte[] data) throws IOException {
        zip.putNextEntry(new ZipEntry(path));
        zip.write(data);
        zip.closeEntry();
    }
}
