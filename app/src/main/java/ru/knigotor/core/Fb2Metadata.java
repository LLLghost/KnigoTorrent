package ru.knigotor.core;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.XMLReader;
import org.xml.sax.ext.DefaultHandler2;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;

/** Reads the bibliographic front matter without converting or downloading the book body. */
public final class Fb2Metadata {
    private static final int MAX_PREFIX_BYTES = 512 * 1024;
    private static final int MAX_DEPTH = 96;
    private static final int MAX_SEQUENCES = 32;

    public final String title;
    public final String language;
    public final String annotation;
    public final String isbn;
    public final List<Sequence> sequences;

    private Fb2Metadata(String title, String language, String annotation, String isbn, List<Sequence> sequences) {
        this.title = title;
        this.language = language;
        this.annotation = annotation;
        this.isbn = isbn;
        this.sequences = Collections.unmodifiableList(new ArrayList<>(sequences));
    }

    public static final class Sequence {
        public final String title;
        public final String number;

        private Sequence(String title, String number) {
            this.title = title;
            this.number = number;
        }
    }

    /**
     * Processes the first FB2 description. The caller owns the stream. XML and decoder buffering
     * can consume a short amount of data beyond the description.
     */
    public static Fb2Metadata read(InputStream input) throws IOException {
        MetadataHandler handler = new MetadataHandler();
        try (BufferedInputStream bytes = new BufferedInputStream(new Prefix(input));
             Reader characters = Fb2Converter.xmlCharacters(bytes)) {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            XMLReader xml = factory.newSAXParser().getXMLReader();
            xml.setContentHandler(handler);
            xml.setErrorHandler(handler);
            xml.setEntityResolver(handler);
            xml.setProperty("http://xml.org/sax/properties/lexical-handler", handler);
            xml.parse(new InputSource(characters));
        } catch (SAXException e) {
            // Some SAX implementations wrap exceptions thrown by a callback.
            if (!handler.finished) {
                String detail = e.getMessage();
                throw new IOException(detail == null ? "Не удалось прочитать описание FB2" : detail, e);
            }
        } catch (ParserConfigurationException e) {
            throw new IOException("Не удалось подготовить XML-парсер FB2", e);
        }
        return handler.result();
    }

    private static final class MetadataHandler extends DefaultHandler2 {
        private final PlainText title = new PlainText(1024);
        private final PlainText language = new PlainText(256);
        private final PlainText annotation = new PlainText(24_000);
        private final PlainText isbn = new PlainText(256);
        private final List<Sequence> sequences = new ArrayList<>();
        private int depth;
        private int sequenceDepth;
        private boolean description;
        private boolean titleInfo;
        private boolean publishInfo;
        private boolean readingTitle;
        private boolean readingLanguage;
        private boolean readingAnnotation;
        private boolean readingIsbn;
        private boolean finished;

        @Override public void startElement(String uri, String name, String qualifiedName, Attributes attributes)
                throws SAXException {
            depth++;
            if (depth > MAX_DEPTH) throw new SAXException("Слишком глубокая структура FB2");
            if (depth == 1 && !"FictionBook".equals(name)) {
                throw new SAXException("Файл не содержит документ FictionBook");
            }
            if (depth == 2) {
                description = "description".equals(name);
                if ("body".equals(name) || "binary".equals(name)) finish();
            }
            if (!description) return;
            if (depth == 3) {
                titleInfo = "title-info".equals(name);
                publishInfo = "publish-info".equals(name);
            }
            if (depth == 4) {
                readingTitle = titleInfo && "book-title".equals(name) && title.isEmpty();
                readingLanguage = titleInfo && "lang".equals(name) && language.isEmpty();
                readingAnnotation = titleInfo && "annotation".equals(name);
                readingIsbn = publishInfo && "isbn".equals(name) && isbn.isEmpty();
            }
            if (titleInfo && "sequence".equals(name)
                    && (depth == 4 || (sequenceDepth != 0 && depth == sequenceDepth + 1))) {
                sequenceDepth = depth;
                addSequence(attributes);
            }
            if (readingAnnotation && "empty-line".equals(name)) annotation.lineBreak(2);
        }

        private void addSequence(Attributes attributes) {
            if (sequences.size() >= MAX_SEQUENCES) return;
            String name = singleLine(attributes.getValue("", "name"), 512);
            if (name.isEmpty()) return;
            String number = attributes.getValue("", "number");
            number = number == null ? "" : number.trim();
            if (number.length() > 64 || !number.matches("(?:[0-9]+(?:[.,][0-9]+)?|[.,][0-9]+)")
                    || !number.matches(".*[1-9].*")) {
                number = "";
            }
            sequences.add(new Sequence(name, number));
        }

        @Override public void endElement(String uri, String name, String qualifiedName) throws SAXException {
            if (readingAnnotation) {
                switch (name) {
                    case "v":
                        annotation.lineBreak(1);
                        break;
                    case "p":
                    case "subtitle":
                    case "text-author":
                    case "stanza":
                    case "annotation":
                        annotation.lineBreak(2);
                        break;
                    default:
                        break;
                }
            }
            if (sequenceDepth == depth) sequenceDepth = depth > 4 ? depth - 1 : 0;
            if (depth == 4) {
                readingTitle = false;
                readingLanguage = false;
                readingAnnotation = false;
                readingIsbn = false;
            } else if (depth == 3) {
                titleInfo = false;
                publishInfo = false;
            } else if (depth == 2 && description) {
                finish();
            }
            depth--;
        }

        private void finish() throws MetadataComplete {
            finished = true;
            throw new MetadataComplete();
        }

        @Override public void characters(char[] text, int start, int count) {
            if (readingAnnotation) annotation.append(text, start, count);
            if (readingTitle) title.append(text, start, count);
            if (readingLanguage && depth == 4) language.append(text, start, count);
            if (readingIsbn) isbn.append(text, start, count);
        }

        @Override public void startDTD(String name, String publicId, String systemId) throws SAXException {
            throw new SAXException("Объявления DTD в FB2 запрещены");
        }

        @Override public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
            throw new SAXException("Внешние XML-ресурсы в FB2 запрещены");
        }

        @Override public InputSource resolveEntity(String name, String publicId, String baseUri, String systemId)
                throws SAXException {
            return resolveEntity(publicId, systemId);
        }

        @Override public void error(SAXParseException error) throws SAXException {
            throw error;
        }

        @Override public void fatalError(SAXParseException error) throws SAXException {
            throw error;
        }

        Fb2Metadata result() {
            return new Fb2Metadata(title.value(), language.value(), annotation.value(), isbn.value(), sequences);
        }
    }

    private static final class MetadataComplete extends SAXException {
        private static final long serialVersionUID = 1;
    }

    private static String singleLine(String text, int limit) {
        if (text == null) return "";
        PlainText value = new PlainText(limit);
        char[] chars = text.toCharArray();
        value.append(chars, 0, chars.length);
        return value.value();
    }

    private static final class PlainText {
        private final int limit;
        private final StringBuilder text = new StringBuilder();
        private int pendingBreak;
        private boolean pendingSpace;
        private boolean truncated;

        PlainText(int limit) {
            this.limit = limit;
        }

        boolean isEmpty() {
            return text.length() == 0;
        }

        void lineBreak(int count) {
            if (!isEmpty()) pendingBreak = Math.max(pendingBreak, count);
            pendingSpace = false;
        }

        void append(char[] chars, int start, int count) {
            for (int i = start; i < start + count && !truncated; i++) {
                char ch = chars[i];
                if (Character.isWhitespace(ch) || Character.isSpaceChar(ch)) {
                    if (!isEmpty() && pendingBreak == 0) pendingSpace = true;
                    continue;
                }
                int separatorLength = pendingBreak > 0 ? pendingBreak : (pendingSpace ? 1 : 0);
                if (text.length() + separatorLength >= limit) {
                    truncated = true;
                    break;
                }
                for (int j = 0; j < pendingBreak; j++) text.append('\n');
                if (pendingSpace) text.append(' ');
                pendingBreak = 0;
                pendingSpace = false;
                text.append(ch);
            }
        }

        String value() {
            if (!truncated) return text.toString();
            int end = text.length();
            if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
            return text.substring(0, end) + "…";
        }
    }

    private static final class Prefix extends InputStream {
        private final InputStream source;
        private int remaining = MAX_PREFIX_BYTES;

        Prefix(InputStream source) {
            this.source = source;
        }

        @Override public int read() throws IOException {
            checkBudget();
            int value = source.read();
            if (value >= 0) remaining--;
            return value;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            checkBudget();
            int count = source.read(buffer, offset, Math.min(length, remaining));
            if (count > 0) remaining -= count;
            return count;
        }

        private void checkBudget() throws IOException {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Чтение описания отменено");
            if (remaining == 0) throw new IOException("Описание FB2 не помещается в первые 512 КиБ книги");
        }
    }
}
