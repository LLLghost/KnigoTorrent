package ru.knigotor.core;

import org.junit.Test;

import java.net.URI;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

public class OpdsCredentialsTest {
    @Test
    public void publicHttpCatalogDoesNotCreateAnAuthorizationHeader() {
        URI catalog = URI.create("http://catalog.example/opds");
        OpdsClient.Credentials credentials = new OpdsClient.Credentials(catalog, "", "");
        assertNull(credentials.forUri(catalog));
        assertNull(credentials.forUri(URI.create("https://catalog.example/opds")));
    }

    @Test
    public void basicAuthRequiresHttpsEvenWithOnlyOneCredentialField() {
        URI catalog = URI.create("http://catalog.example/opds");
        assertThrows(IllegalArgumentException.class, () -> new OpdsClient.Credentials(catalog, "user", ""));
        assertThrows(IllegalArgumentException.class, () -> new OpdsClient.Credentials(catalog, "", "pass"));
        assertThrows(IllegalArgumentException.class, () -> new OpdsClient.Credentials(catalog, "user", "pass"));
    }

    @Test
    public void httpsPasswordWithoutLoginIsRejected() {
        URI catalog = URI.create("https://catalog.example/opds");
        assertThrows(IllegalArgumentException.class, () -> new OpdsClient.Credentials(catalog, "", "pass"));
    }

    @Test
    public void authorizationIsLimitedToOriginalHttpsOrigin() {
        OpdsClient.Credentials credentials = new OpdsClient.Credentials(
                URI.create("https://catalog.example/opds"), "user", "pass");

        assertEquals("Basic dXNlcjpwYXNz", credentials.forUri(URI.create("https://CATALOG.example:443/other")));
        assertNull(credentials.forUri(URI.create("http://catalog.example:443/downgrade")));
        assertNull(credentials.forUri(URI.create("https://catalog.example:444/other-port")));
        assertNull(credentials.forUri(URI.create("https://other.example/same-port")));
    }
}
