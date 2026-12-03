package ru.knigotor.core;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class OpdsWorkflowTest {
    @Test public void readsCatalogFollowsNextSearchAndDownloadsAnEdition() throws Exception {
        byte[] contents = "<FictionBook><body><p>Original fixture text</p></body></FictionBook>"
                .getBytes(StandardCharsets.UTF_8);
        try (ServerSocket server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(8000);
            FutureTask<Void> serving = new FutureTask<>(() -> {
                for (int request = 0; request < 4; request++) {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(3000);
                        BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                        String[] line = input.readLine().split(" ");
                        for (String header; (header = input.readLine()) != null && !header.isEmpty();) { }
                        assertEquals("GET", line[0]);
                        switch (line[1]) {
                            case "/catalog/":
                                reply(socket, "application/atom+xml", atom("<link rel=\"next\" href=\"pages/2\"/>"
                                        + "<link rel=\"search\" href=\"search?q={searchTerms}\"/>"
                                        + entry("Entry one", "book.fb2")).getBytes(StandardCharsets.UTF_8));
                                break;
                            case "/catalog/pages/2":
                                reply(socket, "application/atom+xml",
                                        atom(entry("Entry two", "../book.fb2")).getBytes(StandardCharsets.UTF_8));
                                break;
                            case "/catalog/search?q=empty%20sky":
                                reply(socket, "application/atom+xml",
                                        atom(entry("Empty Sky", "book.fb2")).getBytes(StandardCharsets.UTF_8));
                                break;
                            case "/catalog/book.fb2":
                                reply(socket, "application/x-fictionbook+xml", contents);
                                break;
                            default: throw new AssertionError("Unexpected request: " + line[1]);
                        }
                    }
                }
                return null;
            });
            Thread fixture = new Thread(serving, "opds-fixture");
            fixture.setDaemon(true);
            fixture.start();
            URI uri = URI.create("http://127.0.0.1:" + server.getLocalPort() + "/catalog/");
            OpdsClient.Feed first = OpdsClient.read(uri, null);
            assertEquals("Entry one", first.entries.get(0).title);
            assertEquals("Entry two", OpdsClient.read(first.next.uri, null).entries.get(0).title);
            OpdsClient.Feed result = OpdsClient.read(OpdsClient.searchUri(first, "empty sky", null), null);
            assertEquals("Empty Sky", result.entries.get(0).title);
            OpdsClient.Link file = result.entries.get(0).acquisitions.get(0);
            assertTrue(file.hasRel("http://opds-spec.org/acquisition"));
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            assertEquals(contents.length, OpdsClient.download(file, null, output));
            assertArrayEquals(contents, output.toByteArray());
            serving.get(5, TimeUnit.SECONDS);
        }
    }

    private static String atom(String body) {
        return "<feed xmlns=\"http://www.w3.org/2005/Atom\"><title>Fixture</title>" + body + "</feed>";
    }

    private static String entry(String title, String href) {
        return "<entry><id>urn:book:fixture</id><title>" + title + "</title>"
                + "<link rel=\"http://opds-spec.org/acquisition\" href=\"" + href
                + "\" type=\"application/x-fictionbook+xml\"/></entry>";
    }

    private static void reply(Socket socket, String type, byte[] data) throws IOException {
        OutputStream output = socket.getOutputStream();
        output.write(("HTTP/1.1 200 OK\r\nContent-Type: " + type + "\r\nContent-Length: " + data.length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        output.write(data);
        output.flush();
    }
}
