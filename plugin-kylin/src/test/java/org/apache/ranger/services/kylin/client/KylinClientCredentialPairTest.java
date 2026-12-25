/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.ranger.services.kylin.client;

import static org.junit.Assert.assertEquals;

import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.sun.net.httpserver.HttpServer;

/**
 * Verifies how {@link KylinClient} picks the password for its REST authentication from the
 * password.credential.file / password.alias pair of the service configuration, resolved a second
 * time by the constructor (the first resolution happens in BaseClient.login() and is pinned in
 * agents-common's BaseClientCredentialPairTest). The credentials are observed through the
 * Authorization header the client actually sends to a local HTTP server; the resolver contract
 * itself is pinned in agents-cred.
 */
public class KylinClientCredentialPairTest {

    private static final String SERVICE_NAME           = "kylin-credpair";
    private static final String SERVICE_NAME_NO_PAIR   = "kylin-credpair-none";
    private static final String USERNAME               = "kylin_user";
    private static final String RAW_PASSWORD           = "raw-secret";
    private static final String STORED_SECRET          = "stored-secret";
    private static final String ALIAS                  = "kylin.password";
    private static final String CREDENTIAL_FILE_PROPERTY = "password.credential.file";
    private static final String ALIAS_PROPERTY           = "password.alias";

    @ClassRule
    public static final TemporaryFolder TEMP_FOLDER = new TemporaryFolder();

    private static String storeUrl;

    private HttpServer         server;
    private String             baseUrl;
    private final List<String> authorizationHeaders = new ArrayList<>();

    @BeforeClass
    public static void setUpClass() throws Exception {
        storeUrl = "localjceks://file/" + TEMP_FOLDER.newFile("ranger-kylin-test.jceks").getAbsolutePath();
        createCredentialEntry(storeUrl, ALIAS, STORED_SECRET);
    }

    @Before
    public void setUp() throws Exception {        authorizationHeaders.clear();

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);

        server.createContext("/", exchange -> {
            synchronized (authorizationHeaders) {
                authorizationHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            }

            byte[] body = "[]".getBytes(StandardCharsets.UTF_8);

            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(HttpURLConnection.HTTP_OK, body.length);
            exchange.getResponseBody().write(body);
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
    public void fullPairUsesStoredPasswordForRestAuthentication() throws Exception {
        Map<String, String> configs = baseConfigs();
        configs.put(CREDENTIAL_FILE_PROPERTY, storeUrl);
        configs.put(ALIAS_PROPERTY, ALIAS);

        KylinClient client = new KylinClient(SERVICE_NAME, configs);

        assertEquals("the project list request must succeed", 0, client.getProjectList(null, null).size());
        assertEquals("the Kylin REST request must authenticate with the credential from the store",
                basicAuthHeader(USERNAME, STORED_SECRET), singleAuthorizationHeader());
    }

    @Test
    public void noPairKeepsRawPasswordForRestAuthentication() throws Exception {
        KylinClient client = new KylinClient(SERVICE_NAME_NO_PAIR, baseConfigs());

        assertEquals("the project list request must succeed", 0, client.getProjectList(null, null).size());
        assertEquals("without the credential pair the raw password must authenticate the Kylin REST request",
                basicAuthHeader(USERNAME, RAW_PASSWORD), singleAuthorizationHeader());
    }

    private Map<String, String> baseConfigs() {
        Map<String, String> configs = new HashMap<>();

        configs.put("kylin.url", baseUrl);
        configs.put("username", USERNAME);
        configs.put("password", RAW_PASSWORD);
        configs.put("authtype", "simple");
        configs.put("hadoop.security.authentication", "simple");

        return configs;
    }

    private String singleAuthorizationHeader() {
        synchronized (authorizationHeaders) {
            assertEquals("exactly one request must have been sent to Kylin", 1, authorizationHeaders.size());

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
