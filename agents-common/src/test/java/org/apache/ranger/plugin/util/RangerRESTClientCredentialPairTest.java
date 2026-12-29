/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.  The
 * ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.ranger.plugin.util;

import static org.junit.Assert.assertEquals;

import java.io.File;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.apache.ranger.authorization.hadoop.config.RangerChainedPluginConfig;
import org.apache.ranger.authorization.hadoop.config.RangerPluginConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.sun.net.httpserver.HttpServer;

/**
 * Verifies how {@link RangerRESTClient} builds the basic auth filter from the
 * password.credential.file / password.alias pair: the credentials are observed through the
 * Authorization header the built client actually sends to a local HTTP server.
 */
public class RangerRESTClientCredentialPairTest {

    private static final String SERVICE_TYPE        = "credpair";
    private static final String PARENT_TYPE         = "parentsvc";
    private static final String CHILD_TYPE          = "childsvc";
    private static final String CHILD_NAME          = "child-service";
    private static final String FALLBACK_PREFIX     = "ranger.plugin";
    private static final String USERNAME            = "pluginuser";
    private static final String RAW_PASSWORD        = "raw-secret";
    private static final String STORED_SECRET       = "stored-secret";
    private static final String ALIAS               = "policy.client.password";

    @ClassRule
    public static final TemporaryFolder TEMP_FOLDER = new TemporaryFolder();

    private static String storeUrl;

    private HttpServer         server;
    private String             baseUrl;
    private final List<String> authorizationHeaders = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        if (storeUrl == null) {
            File storeFile = TEMP_FOLDER.newFile("ranger-restclient-test.jceks");
            storeUrl = "localjceks://file/" + storeFile.getAbsolutePath();
            createCredentialEntry(storeUrl, ALIAS, STORED_SECRET);
        }

        authorizationHeaders.clear();

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);

        server.createContext("/", exchange -> {
            synchronized (authorizationHeaders) {
                authorizationHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            }

            exchange.sendResponseHeaders(HttpURLConnection.HTTP_OK, -1);
            exchange.close();
        });

        server.start();

        baseUrl = "http://localhost:" + server.getAddress().getPort();
    }

    @After
    public void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    public void storePasswordIsUsedForBasicAuth() throws Exception {
        RangerPluginConfig config = new RangerPluginConfig(SERVICE_TYPE, null, null, null, null, null);

        setBasicAuthProperties(config, config.getPropertyPrefix());
        setCredentialPair(config, config.getPropertyPrefix());

        assertBasicAuthPassword(config, STORED_SECRET, "the basic auth filter must use the credential from the store");
    }

    @Test
    public void noPairKeepsRawPassword() throws Exception {
        RangerPluginConfig config = new RangerPluginConfig(SERVICE_TYPE, null, null, null, null, null);

        setBasicAuthProperties(config, config.getPropertyPrefix());

        assertBasicAuthPassword(config, RAW_PASSWORD, "without the credential pair the password property must be used");
    }

    @Test
    public void fallbackPrefixWithoutRangerPluginConfig() throws Exception {
        Configuration config = new Configuration();

        setBasicAuthProperties(config, FALLBACK_PREFIX);
        setCredentialPair(config, FALLBACK_PREFIX);

        assertBasicAuthPassword(config, STORED_SECRET, "a plain Configuration must resolve the pair under the ranger.plugin prefix");
    }

    @Test
    public void chainedConfigCarriesCredentialPair() throws Exception {
        RangerPluginConfig parent = new RangerPluginConfig(PARENT_TYPE, null, null, null, null, null);

        setBasicAuthProperties(parent, parent.getPropertyPrefix());
        setCredentialPair(parent, parent.getPropertyPrefix());

        RangerChainedPluginConfig child     = new RangerChainedPluginConfig(CHILD_TYPE, CHILD_NAME, null, parent);
        String                    childPrefix = child.getPropertyPrefix();

        assertEquals("the chained config must carry the credential file of the parent under its own prefix",
                storeUrl, child.get(childPrefix + ".policy.rest.client.password.credential.file"));
        assertEquals("the chained config must carry the credential alias of the parent under its own prefix",
                ALIAS, child.get(childPrefix + ".policy.rest.client.password.alias"));

        assertBasicAuthPassword(child, STORED_SECRET, "the child REST client must use the credential from the store");
    }

    private void assertBasicAuthPassword(Configuration config, String expectedPassword, String message) throws Exception {
        RangerRESTClient restClient = new RangerRESTClient(baseUrl, null, config);

        assertEquals(HttpURLConnection.HTTP_OK, restClient.get("/ping", null).getStatus());
        assertEquals(message, basicAuthHeader(USERNAME, expectedPassword), singleAuthorizationHeader());
    }

    private static void setBasicAuthProperties(Configuration config, String prefix) {
        config.set(prefix + ".policy.rest.client.username", USERNAME);
        config.set(prefix + ".policy.rest.client.password", RAW_PASSWORD);
    }

    private static void setCredentialPair(Configuration config, String prefix) {
        config.set(prefix + ".policy.rest.client.password.credential.file", storeUrl);
        config.set(prefix + ".policy.rest.client.password.alias", ALIAS);
    }

    private String singleAuthorizationHeader() {
        synchronized (authorizationHeaders) {
            assertEquals("exactly one request must have been sent to Ranger Admin", 1, authorizationHeaders.size());

            return authorizationHeaders.get(0);
        }
    }

    private static String basicAuthHeader(String username, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.ISO_8859_1));
    }

    private static void createCredentialEntry(String url, String alias, String value) throws Exception {
        Configuration hadoopConf = new Configuration();
        hadoopConf.set(CredentialProviderFactory.CREDENTIAL_PROVIDER_PATH, url);

        CredentialProvider provider = CredentialProviderFactory.getProviders(hadoopConf).get(0);
        provider.createCredentialEntry(alias, value.toCharArray());
        provider.flush();
    }
}
