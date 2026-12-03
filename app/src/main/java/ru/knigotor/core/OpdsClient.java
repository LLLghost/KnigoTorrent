package ru.knigotor.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.ext.DefaultHandler2;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;

public final class OpdsClient {
    private static final int MAX_FEED_BYTES = 8 * 1024 * 1024;
    private static final int MAX_SEARCH_BYTES = 512 * 1024;
    private static final int MAX_DEPTH = 48;
    private static final int MAX_ELEMENTS = 80_000;
    private static final int MAX_TEXT = 16_000;
    private static final int MAX_REDIRECTS = 5;
    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int READ_TIMEOUT_MS = 18_000;
    private static final long MAX_DOWNLOAD_BYTES = 8L * 1024 * 1024 * 1024;

    private static final String ATOM = "http://www.w3.org/2005/Atom";
    private static final String XML_NS = "http://www.w3.org/XML/1998/namespace";
    private static final String ACQUISITION = "http://opds-spec.org/acquisition";
    private static final String OPENSEARCH = "application/opensearchdescription+xml";
    private static final Pattern TEMPLATE = Pattern.compile("\\{([^{}]+)\\}");
    private static final Pattern TAG = Pattern.compile("(?s)</?[A-Za-z][^>]{0,1024}>");

    private OpdsClient() {
    }

    public static final class Credentials {
        private final URI origin;
        private final String authorization;

        public Credentials(URI catalogUri, String username, String password) {
            origin = validHttp(catalogUri);
            if (origin == null) throw new IllegalArgumentException("Нужен URL каталога HTTP(S).");
            String user = value(username);
            if ((!user.isEmpty() || !value(password).isEmpty()) && !https(origin)) {
                throw new IllegalArgumentException("Для OPDS с логином или паролем нужен адрес https://.");
            }
            if (user.indexOf(':') >= 0) throw new IllegalArgumentException("Имя пользователя не может содержать двоеточие.");
            if (user.isEmpty() && !value(password).isEmpty()) {
                throw new IllegalArgumentException("Для пароля OPDS нужен логин. Добавь каталог заново.");
            }
            authorization = user.isEmpty() ? null : "Basic " + Base64.getEncoder().encodeToString(
                    (user + ":" + value(password)).getBytes(StandardCharsets.UTF_8));
        }

        String forUri(URI uri) {
            return https(uri) && sameOrigin(origin, uri) ? authorization : null;
        }

        private static boolean https(URI uri) {
            return "https".equalsIgnoreCase(uri.getScheme());
        }
    }

    public static final class Link {
        public final String href;
        public final String type;
        public final String title;
        public final String rel;
        public final String format;
        public final URI uri;
        public final boolean audio;
        private final URI base;

        private Link(URI base, String href, String type, String title, String rel) {
            this.base = base;
            this.type = type;
            this.title = title;
            this.rel = rel;
            uri = href.indexOf('{') >= 0 ? null : resolve(base, href);
            this.href = uri == null ? href : uri.toString();
            format = fileFormat(type, uri);
            audio = isAudioFormat(format);
        }

        public boolean hasRel(String relation) {
            for (String part : rel.split("\\s+")) {
                if (part.equalsIgnoreCase(relation)) return true;
            }
            return false;
        }
    }

    public static final class Entry {
        public final String id;
        public final String title;
        public final String author;
        public final String summary;
        public final String group;
        public final List<Link> acquisitions;
        public final Link navigation;
        public final boolean publication;
        public final boolean audio;

        private Entry(String id, String title, String author, String summary, String group,
                      List<Link> acquisitions, Link navigation, boolean publication, boolean audio) {
            this.id = id;
            this.title = title;
            this.author = author;
            this.summary = summary;
            this.group = group;
            this.acquisitions = Collections.unmodifiableList(acquisitions);
            this.navigation = navigation;
            this.publication = publication;
            this.audio = audio;
        }
    }

    public static final class Feed {
        public final URI uri;
        public final String title;
        public final List<Entry> entries;
        public final Link next;
        public final Link search;

        private Feed(URI uri, String title, List<Entry> entries, Link next, Link search) {
            this.uri = uri;
            this.title = title;
            this.entries = Collections.unmodifiableList(entries);
            this.next = next;
            this.search = search;
        }
    }

    public static Feed read(URI uri, Credentials credentials) throws IOException {
        try (Response response = open(uri, credentials,
                "application/opds+json, application/atom+xml, application/json;q=0.9, text/xml;q=0.8, */*;q=0.1")) {
            return parse(response.input, response.uri);
        }
    }

    public static Feed parse(InputStream input, URI uri) throws IOException {
        URI base = checkedUri(uri);
        byte[] bytes = readBytes(input, MAX_FEED_BYTES);
        int start = byteStart(bytes);
        if (start < bytes.length && bytes[start] == '{') {
            try {
                return parseJson(bytes, start, base);
            } catch (JSONException error) {
                throw new IOException("Не удалось прочитать каталог OPDS JSON.");
            }
        }
        return parseAtom(parseXml(bytes, base), base);
    }

    public static URI searchUri(Feed feed, String query, Credentials credentials) throws IOException {
        String text = value(query).trim();
        if (text.isEmpty()) throw new IOException("Введите поисковый запрос.");
        Link search = feed.search;
        if (search == null) throw new IOException("В этом каталоге нет поиска.");
        if (search.href.indexOf('{') >= 0) return expand(search.base, search.href, text);
        if (search.uri == null) throw new IOException("Ссылка поиска повреждена.");

        try (Response response = open(search.uri, credentials, OPENSEARCH + ", application/xml, text/xml")) {
            XmlNode description = parseXml(readBytes(response.input, MAX_SEARCH_BYTES), response.uri);
            if (!description.name.equals("OpenSearchDescription")) {
                throw new IOException("Сервер не вернул описание поиска OpenSearch.");
            }
            XmlNode fallback = null;
            for (XmlNode option : description.children("Url")) {
                String template = option.attr("template");
                if (template.isEmpty() || !value(option.attr("method")).isEmpty()
                        && !option.attr("method").equalsIgnoreCase("get")) continue;
                String type = mime(option.attr("type"));
                if (type.equals("application/opds+json")
                        || (type.equals("application/atom+xml") && option.attr("type").contains("opds"))) {
                    return expand(option.base, template, text);
                }
                if (type.equals("application/atom+xml") && fallback == null) fallback = option;
            }
            if (fallback != null) return expand(fallback.base, fallback.attr("template"), text);
        }
        throw new IOException("Каталог не указал адрес поиска книг.");
    }

    public static long download(Link link, Credentials credentials, OutputStream output) throws IOException {
        if (link == null || link.uri == null || link.format.isEmpty()) {
            throw new IOException("В каталоге нет прямой ссылки на файл.");
        }
        return download(link.uri, credentials, output);
    }

    public static long download(URI uri, Credentials credentials, OutputStream output) throws IOException {
        try (Response response = open(uri, credentials, "*/*")) {
            String type = mime(response.connection.getContentType());
            if (type.equals("text/html") || isFeed(type) || type.equals("application/json")
                    || type.endsWith("+json")) {
                throw new IOException("Сервер вернул страницу каталога вместо файла.");
            }
            long expected = response.connection.getContentLengthLong();
            if (expected > MAX_DOWNLOAD_BYTES) {
                throw new IOException("Файл превышает допустимый размер 8 ГиБ.");
            }
            long received = copy(response.input, output, MAX_DOWNLOAD_BYTES);
            if (received == 0) throw new IOException("Сервер вернул пустой файл.");
            String encoding = value(response.connection.getContentEncoding());
            if ((encoding.isEmpty() || encoding.equalsIgnoreCase("identity"))
                    && expected >= 0 && received != expected) {
                throw new IOException("Сервер передал файл не полностью.");
            }
            return received;
        }
    }

    private static final class Response implements AutoCloseable {
        final URI uri;
        final HttpURLConnection connection;
        final InputStream input;

        Response(URI uri, HttpURLConnection connection, InputStream input) {
            this.uri = uri;
            this.connection = connection;
            this.input = input;
        }

        @Override public void close() throws IOException {
            try {
                input.close();
            } finally {
                connection.disconnect();
            }
        }
    }

    private static Response open(URI uri, Credentials credentials, String accept) throws IOException {
        URI current = checkedUri(uri);
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            checkInterrupted();
            HttpURLConnection connection;
            try {
                connection = (HttpURLConnection) current.toURL().openConnection();
            } catch (IOException error) {
                throw new IOException("Не удалось открыть соединение с каталогом.");
            }
            boolean keep = false;
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(READ_TIMEOUT_MS);
                connection.setRequestProperty("Accept", accept);
                connection.setRequestProperty("Accept-Encoding", "identity");
                String authorization = credentials == null ? null : credentials.forUri(current);
                if (authorization != null) connection.setRequestProperty("Authorization", authorization);

                int status;
                try {
                    status = connection.getResponseCode();
                } catch (IOException error) {
                    checkInterrupted();
                    throw new IOException("Нет ответа от сервера каталога.");
                }
                if (redirect(status)) {
                    URI target = resolve(current, connection.getHeaderField("Location"));
                    if (target == null) throw new IOException("Сервер вернул неверный адрес переадресации.");
                    if (hop == MAX_REDIRECTS) throw new IOException("Слишком много переадресаций.");
                    current = target;
                    continue;
                }
                if (status == 401 || status == 403) {
                    throw new IOException("Сервер отклонил доступ. Проверьте данные входа.");
                }
                if (status < 200 || status >= 300) {
                    throw new IOException("Сервер вернул ошибку HTTP " + status + ".");
                }
                if (status == 206) throw new IOException("Сервер вернул только часть файла.");
                checkInterrupted();
                InputStream input;
                try {
                    input = connection.getInputStream();
                    if ("gzip".equalsIgnoreCase(connection.getContentEncoding())) input = new GZIPInputStream(input);
                } catch (IOException error) {
                    throw new IOException("Не удалось прочитать ответ сервера.");
                }
                keep = true;
                return new Response(current, connection, input);
            } finally {
                if (!keep) connection.disconnect();
            }
        }
        throw new IOException("Слишком много переадресаций.");
    }

    private static boolean redirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static boolean sameOrigin(URI left, URI right) {
        return left.getScheme().equalsIgnoreCase(right.getScheme())
                && left.getHost().equalsIgnoreCase(right.getHost()) && port(left) == port(right);
    }

    private static int port(URI uri) {
        if (uri.getPort() >= 0) return uri.getPort();
        return uri.getScheme().equalsIgnoreCase("https") ? 443 : 80;
    }

    private static URI checkedUri(URI uri) throws IOException {
        URI result = validHttp(uri);
        if (result == null) throw new IOException("Нужен URL каталога HTTP(S).");
        return result;
    }

    private static URI validHttp(URI uri) {
        if (uri == null || uri.getScheme() == null || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getPort() > 65535 || uri.getPort() == 0
                || (!uri.getScheme().equalsIgnoreCase("http") && !uri.getScheme().equalsIgnoreCase("https"))) return null;
        String ascii = uri.toASCIIString();
        int fragment = ascii.indexOf('#');
        return URI.create(fragment < 0 ? ascii : ascii.substring(0, fragment));
    }

    private static URI resolve(URI base, String href) {
        String target = value(href).trim();
        if (target.isEmpty()) return null;
        try {
            URI location = URI.create(target.replace(" ", "%20"));
            if (target.charAt(0) == '?') {
                String original = base.toASCIIString();
                int query = original.indexOf('?');
                location = URI.create((query < 0 ? original : original.substring(0, query)) + target.replace(" ", "%20"));
            }
            return validHttp(base.resolve(location));
        } catch (IllegalArgumentException error) {
            return null;
        }
    }

    private static byte[] readBytes(InputStream input, int maximum) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        copy(input, output, maximum);
        return output.toByteArray();
    }

    private static long copy(InputStream input, OutputStream output, long maximum) throws IOException {
        byte[] block = new byte[32 * 1024];
        long total = 0;
        while (true) {
            checkInterrupted();
            int size;
            try {
                size = input.read(block);
            } catch (IOException error) {
                checkInterrupted();
                throw new IOException("Соединение прервалось при чтении.");
            }
            if (size < 0) break;
            if (size > maximum - total) throw new IOException("Ответ сервера превышает допустимый размер.");
            output.write(block, 0, size);
            total += size;
        }
        checkInterrupted();
        return total;
    }

    private static int byteStart(byte[] bytes) {
        int index = bytes.length >= 3 && (bytes[0] & 255) == 0xef
                && (bytes[1] & 255) == 0xbb && (bytes[2] & 255) == 0xbf ? 3 : 0;
        while (index < bytes.length && (bytes[index] == ' ' || bytes[index] == '\t'
                || bytes[index] == '\r' || bytes[index] == '\n')) index++;
        return index;
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Операция отменена.");
    }

    private static Feed parseAtom(XmlNode root, URI base) throws IOException {
        if ((!root.name.equals("feed") && !root.name.equals("entry"))
                || (!root.namespace.isEmpty() && !root.namespace.equals(ATOM))) {
            throw new IOException("Ответ сервера не является каталогом OPDS.");
        }
        List<Entry> entries = new ArrayList<>();
        String title = root.childText("title");
        List<Link> links = atomLinks(root);
        if (root.name.equals("entry")) addAtomEntry(entries, root);
        else for (XmlNode child : root.children("entry")) addAtomEntry(entries, child);
        return new Feed(base, title, entries, relation(links, "next"), searchLink(links));
    }

    private static void addAtomEntry(List<Entry> result, XmlNode entry) {
        List<Link> links = atomLinks(entry);
        List<Link> acquisitions = acquisitions(links);
        Link navigation = navigation(links);
        String title = entry.childText("title");
        boolean publication = hasAcquisition(links)
                || (navigation != null && isAtomEntry(navigation.type));
        if (title.isEmpty() || (!publication && navigation == null)) return;
        Set<String> authors = new LinkedHashSet<>();
        for (XmlNode author : entry.children("author")) {
            String name = author.childText("name");
            if (name.isEmpty()) name = author.text();
            if (!name.isEmpty()) authors.add(name);
        }
        String summary = entry.childText("summary");
        if (summary.isEmpty()) summary = entry.childText("content");
        String id = entry.childText("id");
        result.add(entry(id, title, String.join(", ", authors), summary, "", acquisitions, navigation,
                publication, hasAudio(links)));
    }

    private static List<Link> atomLinks(XmlNode node) {
        List<Link> result = new ArrayList<>();
        for (XmlNode link : node.children("link")) {
            addLink(result, link.base, link.attr("href"), link.attr("type"), link.attr("title"), link.attr("rel"));
        }
        return result;
    }

    private static Feed parseJson(byte[] bytes, int start, URI base) throws JSONException, IOException {
        String json = new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8);
        guardJson(json);
        JSONObject root = new JSONObject(json);
        List<Link> links = jsonLinks(root.optJSONArray("links"), base);
        JSONObject metadata = root.optJSONObject("metadata");
        String title = metadata == null ? "" : jsonText(metadata.opt("title"));
        if (!root.has("navigation") && !root.has("publications") && !root.has("groups")
                && !root.has("facets") && !(metadata != null && root.has("links"))) {
            throw new IOException("Ответ сервера не является каталогом OPDS.");
        }
        List<Entry> entries = new ArrayList<>();
        addJsonFeed(entries, root, base, "");
        if (!root.has("navigation") && !root.has("publications") && !root.has("groups") && metadata != null) {
            addJsonPublication(entries, root, base, "");
        }
        JSONArray groups = root.optJSONArray("groups");
        if (groups != null) {
            for (int index = 0; index < groups.length(); index++) {
                JSONObject group = groups.optJSONObject(index);
                if (group == null) continue;
                JSONObject groupMetadata = group.optJSONObject("metadata");
                String groupTitle = groupMetadata == null ? "" : jsonText(groupMetadata.opt("title"));
                List<Link> groupLinks = jsonLinks(group.optJSONArray("links"), base);
                Link groupFeed = relation(groupLinks, "self");
                if (groupFeed != null && groupFeed.uri != null && !base.equals(groupFeed.uri) && !groupTitle.isEmpty()) {
                    entries.add(entry(groupFeed.href, groupTitle, "", "", "", Collections.emptyList(),
                            groupFeed, false, false));
                }
                addJsonFeed(entries, group, base, groupTitle);
            }
        }
        return new Feed(base, title, entries, relation(links, "next"), searchLink(links));
    }

    private static void addJsonFeed(List<Entry> entries, JSONObject feed, URI base, String group) {
        JSONArray children = feed.optJSONArray("navigation");
        if (children != null) {
            for (int index = 0; index < children.length(); index++) {
                JSONObject json = children.optJSONObject(index);
                if (json == null) continue;
                Link link = jsonLink(json, base);
                if (link != null && link.uri != null) {
                    String title = link.title.isEmpty() ? "Открыть раздел" : link.title;
                    entries.add(entry(link.href, title, "", "", group, Collections.emptyList(), link, false, false));
                }
            }
        }
        JSONArray publications = feed.optJSONArray("publications");
        if (publications != null) {
            for (int index = 0; index < publications.length(); index++) {
                JSONObject publication = publications.optJSONObject(index);
                if (publication != null) addJsonPublication(entries, publication, base, group);
            }
        }
    }

    private static void addJsonPublication(List<Entry> entries, JSONObject publication, URI base, String group) {
        JSONObject metadata = publication.optJSONObject("metadata");
        if (metadata == null) return;
        String title = jsonText(metadata.opt("title"));
        if (title.isEmpty()) return;
        List<Link> links = jsonLinks(publication.optJSONArray("links"), base);
        List<Link> files = acquisitions(links);
        Object rawAuthors = metadata.opt("author");
        Set<String> names = new LinkedHashSet<>();
        addAuthors(names, rawAuthors);
        String description = jsonText(metadata.opt("description"));
        String id = jsonText(metadata.opt("identifier"));
        String profile = jsonText(metadata.opt("@type")).toLowerCase(Locale.ROOT);
        entries.add(entry(id, title, String.join(", ", names), description, group, files, navigation(links),
                true, hasAudio(files) || profile.endsWith("/audiobook") || profile.equals("audiobook")));
    }

    private static void addAuthors(Set<String> names, Object element) {
        if (element instanceof JSONArray) {
            JSONArray values = (JSONArray) element;
            for (int index = 0; index < values.length(); index++) {
                Object member = values.opt(index);
                if (!(member instanceof JSONArray)) addAuthors(names, member);
            }
        } else {
            String name = jsonText(element instanceof JSONObject ? ((JSONObject) element).opt("name") : element);
            if (!name.isEmpty()) names.add(name);
        }
    }

    private static String jsonText(Object element) {
        if (element instanceof String) return limited((String) element).trim();
        if (element instanceof JSONObject) {
            JSONObject localized = (JSONObject) element;
            String prefer = Locale.getDefault().getLanguage();
            String text = localized.optString(prefer, "");
            if (text.isEmpty()) text = localized.optString("en", "");
            if (text.isEmpty()) {
                Iterator<String> keys = localized.keys();
                while (keys.hasNext() && text.isEmpty()) {
                    Object next = localized.opt(keys.next());
                    if (next instanceof String) text = (String) next;
                }
            }
            return limited(text).trim();
        }
        return "";
    }

    private static List<Link> jsonLinks(JSONArray array, URI base) {
        List<Link> result = new ArrayList<>();
        if (array != null) {
            for (int index = 0; index < array.length(); index++) {
                JSONObject object = array.optJSONObject(index);
                if (object == null) continue;
                Link link = jsonLink(object, base);
                if (link != null) result.add(link);
            }
        }
        return result;
    }

    private static Link jsonLink(JSONObject object, URI base) {
        Object raw = object.opt("rel");
        List<String> rels = new ArrayList<>();
        if (raw instanceof JSONArray) {
            JSONArray array = (JSONArray) raw;
            for (int index = 0; index < array.length(); index++) {
                Object part = array.opt(index);
                if (part instanceof String) rels.add((String) part);
            }
        } else if (raw instanceof String) {
            rels.add((String) raw);
        }
        List<Link> holder = new ArrayList<>(1);
        addLink(holder, base, jsonText(object.opt("href")), jsonText(object.opt("type")),
                jsonText(object.opt("title")), String.join(" ", rels));
        return holder.isEmpty() ? null : holder.get(0);
    }

    private static void guardJson(String json) throws IOException {
        boolean string = false;
        boolean escaped = false;
        int depth = 0;
        int elements = 0;
        for (int index = 0; index < json.length(); index++) {
            char letter = json.charAt(index);
            if (string) {
                if (escaped) escaped = false;
                else if (letter == '\\') escaped = true;
                else if (letter == '"') string = false;
            } else if (letter == '"') {
                string = true;
            } else if (letter == '{' || letter == '[') {
                if (++depth > MAX_DEPTH) throw new IOException("Слишком много вложений в OPDS JSON.");
            } else if (letter == '}' || letter == ']') {
                depth--;
            } else if (letter == ',' || letter == ':') {
                if (++elements > MAX_ELEMENTS) throw new IOException("Слишком много элементов в OPDS JSON.");
            } else if (letter == '/' || letter == '#' || letter == '\'') {
                // The platform JSON decoder also accepts comments/single-quoted strings.
                // Accept only standard JSON so the structural depth check covers all input.
                throw new IOException("Каталог содержит нестандартный JSON.");
            }
        }
    }

    private static Entry entry(String id, String title, String author, String summary, String group,
                               List<Link> files, Link navigation, boolean publication, boolean audio) {
        if (id.isEmpty()) id = navigation == null ? title : navigation.href;
        return new Entry(id, title, author, visibleText(summary), group, files, navigation, publication, audio);
    }

    private static boolean hasAudio(List<Link> links) {
        for (Link link : links) {
            if (link.audio || mime(link.type).equals("application/audiobook+json")) return true;
        }
        return false;
    }

    private static String visibleText(String summary) {
        return TAG.matcher(limited(summary)).replaceAll(" ")
                .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&amp;", "&").trim();
    }

    private static void addLink(List<Link> result, URI base, String href, String type, String title, String rel) {
        String target = value(href).trim();
        if (target.isEmpty() || target.length() > MAX_TEXT) return;
        Link link = new Link(base, target, type, title, rel);
        if (link.uri != null || (link.hasRel("search") && TEMPLATE.matcher(target).find())) result.add(link);
    }

    private static List<Link> acquisitions(List<Link> links) {
        List<Link> result = new ArrayList<>();
        for (Link link : links) {
            if (link.uri == null || link.format.isEmpty()) continue;
            for (String rel : link.rel.split("\\s+")) {
                String kind = rel.startsWith("https://opds-spec.org/acquisition")
                        ? "http" + rel.substring(5) : rel;
                if (kind.equals(ACQUISITION) || kind.equals(ACQUISITION + "/open-access")
                        || kind.equals(ACQUISITION + "/sample") || kind.equals(ACQUISITION + "/borrow")
                        || kind.equals("acquisition")) {
                    result.add(link);
                    break;
                }
            }
        }
        return result;
    }

    private static boolean hasAcquisition(List<Link> links) {
        for (Link link : links) {
            for (String rel : link.rel.split("\\s+")) {
                if (rel.equals("acquisition") || rel.equals(ACQUISITION)
                        || rel.startsWith(ACQUISITION + "/")
                        || rel.equals("https://opds-spec.org/acquisition")
                        || rel.startsWith("https://opds-spec.org/acquisition/")) return true;
            }
        }
        return false;
    }

    private static Link navigation(List<Link> links) {
        Link alternate = null;
        for (Link link : links) {
            if (link.uri == null || link.hasRel("search") || link.hasRel("self")) continue;
            if (link.hasRel("subsection")) return link;
            if (isFeed(link.type)) {
                if (link.hasRel("alternate")) alternate = link;
                else return link;
            }
        }
        return alternate;
    }

    private static Link relation(List<Link> links, String name) {
        for (Link link : links) if (link.hasRel(name)) return link;
        return null;
    }

    private static Link searchLink(List<Link> links) {
        Link result = null;
        for (Link link : links) {
            if (!link.hasRel("search")) continue;
            if (link.href.indexOf('{') >= 0 || mime(link.type).equals(OPENSEARCH)) return link;
            if (result == null) result = link;
        }
        return result;
    }

    private static boolean isFeed(String type) {
        String mime = mime(type);
        return mime.equals("application/atom+xml") || mime.equals("application/opds+json")
                || mime.equals("application/opds-publication+json");
    }

    private static boolean isAtomEntry(String type) {
        return mime(type).equals("application/atom+xml")
                && type.toLowerCase(Locale.ROOT).replace(" ", "").contains("type=entry");
    }

    private static String fileFormat(String type, URI uri) {
        String mime = mime(type);
        if (uri == null || mime.equals("text/html") || mime.contains("readium.lcp")
                || mime.equals("application/audiobook+json") || isFeed(type)
                || mime.equals("application/json") || mime.equals("application/webpub+json")) return "";
        String path = value(uri.getPath()).toLowerCase(Locale.ROOT);
        String extension = suffix(path);
        switch (mime) {
            case "application/epub+zip": return "epub";
            case "application/x-fictionbook+xml":
            case "application/x-fictionbook":
            case "application/fb2+xml":
            case "application/fb2": return extension.equals("fb2.zip") ? extension : "fb2";
            case "application/x-fictionbook+zip":
            case "application/fb2+zip": return "fb2.zip";
            case "application/pdf": return "pdf";
            case "text/plain": return "txt";
            case "application/x-mobipocket-ebook": return "mobi";
            case "application/vnd.amazon.ebook": return extension.equals("azw3") ? extension : "azw";
            case "application/vnd.comicbook+zip":
            case "application/x-cbz": return "cbz";
            case "application/vnd.comicbook-rar":
            case "application/x-cbr": return "cbr";
            case "application/rtf":
            case "text/rtf": return "rtf";
            case "image/vnd.djvu": return "djvu";
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document": return "docx";
            case "audio/mpeg":
            case "audio/mp3": return "mp3";
            case "audio/x-m4b":
            case "audio/m4b": return "m4b";
            case "audio/mp4":
            case "audio/m4a":
            case "audio/x-m4a": return extension.equals("m4b") ? extension : "m4a";
            case "audio/aac": return "aac";
            case "audio/flac":
            case "audio/x-flac": return "flac";
            case "audio/ogg":
            case "application/ogg": return extension.equals("opus") ? extension : "ogg";
            case "audio/opus": return "opus";
            case "audio/wave":
            case "audio/wav":
            case "audio/x-wav": return "wav";
            case "application/zip":
            case "application/x-zip-compressed": return extension.isEmpty() ? "zip" : extension;
            case "application/octet-stream":
            case "binary/octet-stream":
            case "": return extension;
            default: return extension;
        }
    }

    private static String suffix(String path) {
        if (path.endsWith(".fb2.zip")) return "fb2.zip";
        int dot = path.lastIndexOf('.');
        if (dot < 0) return "";
        String value = path.substring(dot + 1);
        switch (value) {
            case "epub": case "fb2": case "pdf": case "txt": case "zip": case "mobi": case "azw":
            case "azw3": case "cbz": case "cbr": case "rtf": case "djvu": case "docx":
            case "mp3": case "m4b": case "m4a": case "flac": case "ogg": case "opus": case "wav": case "aac":
                return value;
            default: return "";
        }
    }

    private static boolean isAudioFormat(String value) {
        switch (value) {
            case "mp3": case "m4b": case "m4a": case "flac": case "ogg": case "opus": case "wav": case "aac":
                return true;
            default: return false;
        }
    }

    private static String mime(String type) {
        String value = value(type);
        int parameter = value.indexOf(';');
        return (parameter < 0 ? value : value.substring(0, parameter)).toLowerCase(Locale.ROOT).trim();
    }

    private static String value(String value) {
        return value == null ? "" : value;
    }

    private static String limited(String value) {
        return value.length() <= MAX_TEXT ? value : value.substring(0, MAX_TEXT);
    }

    private static URI expand(URI base, String template, String query) throws IOException {
        Matcher matcher = TEMPLATE.matcher(template);
        StringBuffer result = new StringBuffer();
        boolean queried = false;
        while (matcher.find()) {
            String expression = matcher.group(1);
            char operator = "?&/;.+#".indexOf(expression.charAt(0)) >= 0 ? expression.charAt(0) : 0;
            String variables = operator == 0 ? expression : expression.substring(1);
            List<String> expansions = new ArrayList<>();
            for (String raw : variables.split(",")) {
                String name = raw.endsWith("*") || raw.endsWith("?") ? raw.substring(0, raw.length() - 1) : raw;
                int prefix = name.indexOf(':');
                if (prefix >= 0) name = name.substring(0, prefix);
                String replacement;
                switch (name) {
                    case "query":
                    case "searchTerms":
                    case "q":
                        replacement = query;
                        queried = true;
                        break;
                    case "count": replacement = "50"; break;
                    case "startIndex":
                    case "startPage": replacement = "1"; break;
                    case "inputEncoding":
                    case "outputEncoding": replacement = "UTF-8"; break;
                    case "language": replacement = "*"; break;
                    default: continue;
                }
                if (prefix >= 0) {
                    try {
                        int length = Integer.parseInt(raw.substring(prefix + 1));
                        if (length >= 0 && replacement.codePointCount(0, replacement.length()) > length) {
                            replacement = replacement.substring(0, replacement.offsetByCodePoints(0, length));
                        }
                    } catch (NumberFormatException ignored) {
                        continue;
                    }
                }
                String encoded = encode(replacement);
                if (operator == '?' || operator == '&' || operator == ';') encoded = encode(name) + "=" + encoded;
                expansions.add(encoded);
            }
            String separator = operator == '?' || operator == '&' ? "&"
                    : operator == '/' || operator == ';' || operator == '.' ? String.valueOf(operator) : ",";
            String initial = operator == '?' || operator == '&' || operator == '/' || operator == ';'
                    || operator == '.' || operator == '#' ? String.valueOf(operator) : "";
            String expanded = expansions.isEmpty() ? "" : initial + String.join(separator, expansions);
            matcher.appendReplacement(result, Matcher.quoteReplacement(expanded));
        }
        matcher.appendTail(result);
        URI uri = queried ? resolve(base, result.toString()) : null;
        if (uri == null) throw new IOException("Шаблон поиска OPDS не поддерживается.");
        return uri;
    }

    private static String encode(String text) {
        StringBuilder result = new StringBuilder();
        for (byte unit : text.getBytes(StandardCharsets.UTF_8)) {
            int value = unit & 255;
            if ((value >= 'a' && value <= 'z') || (value >= 'A' && value <= 'Z')
                    || (value >= '0' && value <= '9') || "-._~".indexOf(value) >= 0) {
                result.append((char) value);
            } else {
                result.append('%').append(Character.toUpperCase(Character.forDigit(value >>> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(value & 15, 16)));
            }
        }
        return result.toString();
    }

    private static XmlNode parseXml(byte[] data, URI base) throws IOException {
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            XMLReader reader = factory.newSAXParser().getXMLReader();
            XmlHandler handler = new XmlHandler(base);
            reader.setContentHandler(handler);
            reader.setEntityResolver(handler);
            reader.setErrorHandler(handler);
            reader.setProperty("http://xml.org/sax/properties/lexical-handler", handler);
            reader.parse(new InputSource(new ByteArrayInputStream(data)));
            if (handler.root == null) throw new IOException("Пустой ответ каталога OPDS.");
            return handler.root;
        } catch (ParserConfigurationException | SAXException error) {
            checkInterrupted();
            throw new IOException("Не удалось прочитать каталог OPDS XML.");
        }
    }

    private static final class XmlNode {
        final String name;
        final String namespace;
        final URI base;
        final Map<String, String> attrs = new LinkedHashMap<>();
        final List<XmlNode> children = new ArrayList<>();
        StringBuilder text;

        XmlNode(String name, String namespace, URI base) {
            this.name = name;
            this.namespace = namespace;
            this.base = base;
        }

        String attr(String key) {
            return value(attrs.get(key));
        }

        List<XmlNode> children(String name) {
            List<XmlNode> result = new ArrayList<>();
            for (XmlNode child : children) if (child.name.equals(name)) result.add(child);
            return result;
        }

        String childText(String name) {
            for (XmlNode child : children) if (child.name.equals(name)) return child.text();
            return "";
        }

        String text() {
            return text == null ? "" : text.toString().trim();
        }
    }

    private static final class XmlHandler extends DefaultHandler2 {
        private final URI origin;
        private final Deque<XmlNode> stack = new ArrayDeque<>();
        private int elements;
        XmlNode root;

        XmlHandler(URI origin) {
            this.origin = origin;
        }

        @Override public void startDTD(String name, String publicId, String systemId) throws SAXException {
            throw new SAXException("DTD is disabled");
        }

        @Override public InputSource resolveEntity(String name, String publicId, String baseUri,
                                                   String systemId) throws SAXException {
            throw new SAXException("External entities are disabled");
        }

        @Override public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
            throw new SAXException("External entities are disabled");
        }

        @Override public void startElement(String ns, String name, String qName, Attributes attrs) throws SAXException {
            if (Thread.currentThread().isInterrupted()) throw new SAXException("Interrupted");
            if (stack.size() >= MAX_DEPTH || ++elements > MAX_ELEMENTS) throw new SAXException("XML limit");
            separateBlock(name);
            URI base = stack.isEmpty() ? origin : stack.peek().base;
            URI next = resolve(base, attrs.getValue(XML_NS, "base"));
            XmlNode node = new XmlNode(name, ns, next == null ? base : next);
            for (int index = 0; index < attrs.getLength(); index++) {
                String key = attrs.getLocalName(index);
                switch (key) {
                    case "href": case "title": case "rel": case "type": case "template": case "method":
                        node.attrs.put(key, limited(attrs.getValue(index)));
                        break;
                    default:
                        break;
                }
            }
            if (stack.isEmpty()) root = node;
            else stack.peek().children.add(node);
            stack.push(node);
        }

        @Override public void characters(char[] chars, int offset, int length) {
            for (XmlNode node : stack) {
                switch (node.name) {
                    case "title": case "name": case "author": case "content": case "summary": case "id":
                        if (node.text == null) node.text = new StringBuilder();
                        int allowed = Math.min(length, MAX_TEXT - node.text.length());
                        if (allowed > 0) node.text.append(chars, offset, allowed);
                        break;
                    default:
                        break;
                }
            }
        }

        @Override public void endElement(String ns, String name, String qName) {
            stack.pop();
            separateBlock(name);
        }

        private void separateBlock(String name) {
            if (!name.equals("p") && !name.equals("div") && !name.equals("br") && !name.equals("li")) return;
            for (XmlNode node : stack) {
                if (node.text != null && node.text.length() < MAX_TEXT && node.text.length() > 0
                        && !Character.isWhitespace(node.text.charAt(node.text.length() - 1))) {
                    node.text.append(' ');
                }
            }
        }
    }
}
