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

package org.apache.ranger.server.tomcat;

import org.apache.commons.lang3.StringUtils;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.entity.ContentType;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.nio.entity.NStringEntity;
import org.apache.http.util.EntityUtils;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.logging.Logger;

public class OpenSearchIndexBootStrapper extends Thread {
    private static final Logger LOG = Logger.getLogger(OpenSearchIndexBootStrapper.class.getName());

    private static final String CONFIG_PREFIX     = "ranger.audit.opensearch";
    private static final String CONFIG_URLS       = CONFIG_PREFIX + ".urls";
    private static final String CONFIG_PORT       = CONFIG_PREFIX + ".port";
    private static final String CONFIG_PROTOCOL   = CONFIG_PREFIX + ".protocol";
    private static final String CONFIG_USER       = CONFIG_PREFIX + ".user";
    private static final String CONFIG_PASSWORD   = CONFIG_PREFIX + ".password";
    private static final String CONFIG_PASSWORD_CREDENTIAL_FILE = CONFIG_PREFIX + ".password.credential.file";
    private static final String CONFIG_PASSWORD_ALIAS          = CONFIG_PREFIX + ".password.alias";
    private static final String CONFIG_INDEX      = CONFIG_PREFIX + ".index";
    private static final String CONFIG_INTERVAL   = CONFIG_PREFIX + ".time.interval";
    private static final String CONFIG_SHARDS     = CONFIG_PREFIX + ".no.shards";
    private static final String CONFIG_REPLICAS   = CONFIG_PREFIX + ".no.replica";
    private static final String CONFIG_MAX_RETRY  = CONFIG_PREFIX + ".max.retry";
    private static final String CONFIG_AUTH_TYPE  = CONFIG_PREFIX + ".authentication.type";
    private static final String CONFIG_KRB_PRINCIPAL = CONFIG_PREFIX + ".kerberos.principal";
    private static final String CONFIG_KRB_KEYTAB    = CONFIG_PREFIX + ".kerberos.keytab";
    private static final String CONFIG_KRB_STRIP_PORT   = CONFIG_PREFIX + ".kerberos.strip.port";
    private static final String CONFIG_KRB_USE_CANONICAL = CONFIG_PREFIX + ".kerberos.use.canonical.hostname";
    private static final String CONFIG_MAX_RESULT_WINDOW  = CONFIG_PREFIX + ".max.result.window";

    private static final String AUTH_TYPE_KERBEROS = "kerberos";

    /**
     * A permanent bootstrap configuration problem (unknown auth type or
     * incomplete Kerberos credentials): retrying cannot fix it,
     * so the thread exits immediately instead of spinning until maxRetry.
     */
    private static class BootstrapConfigurationException extends RuntimeException {
        BootstrapConfigurationException(String message, Throwable cause) {
            super(message, cause);
        }
    }
    private static final String SCHEMA_FILE_NAME  = "ranger_opensearch_schema.json";

    // Same role as Solr key_lower_case: one token, lowercased.
    private static final String KEY_LOWER_CASE_NORMALIZER = "key_lower_case";

    private volatile RestClient client;
    private String  index;
    private String  urls;
    private String  protocol;
    private String  user;
    private String  password;
    private String  authType;
    private String  kerberosPrincipal;
    private String  kerberosKeytab;
    private boolean kerberosStripPort           = true;
    private boolean kerberosUseCanonicalHostname = true;
    private int     port;
    private volatile int  noOfShards;
    private volatile int  noOfReplicas;
    private volatile int  maxRetry;
    private volatile int  maxResultWindow;
    private volatile long timeInterval;

    @Override
    public void run() {
        LOG.info("OpenSearchIndexBootStrapper: starting...");

        readConfig();

        if (StringUtils.isBlank(urls) || "NONE".equalsIgnoreCase(urls)) {
            LOG.severe("OpenSearch URL is not configured. Aborting bootstrap.");

            return;
        }

        int retryCounter = 0;

        try {
            while (maxRetry == -1 || retryCounter < maxRetry) {
                retryCounter++;

                try {
                    LOG.info("Trying to acquire OpenSearch connection");

                    connect();

                    if (client == null) {
                        logErrorAndWait(retryCounter, "Failed to create OpenSearch client");

                        continue;
                    }

                    LOG.info("Connection to OpenSearch established successfully");

                    if (indexExists()) {
                        // Existing indexes keep the OpenSearch default of 10,000 until this is applied.
                        updateMaxResultWindow();

                        LOG.info("Index '" + index + "' already exists. Bootstrap complete.");

                        return;
                    }

                    createIndex();

                    LOG.info("Index '" + index + "' created successfully.");

                    return;
                } catch (BootstrapConfigurationException e) {
                    // a misconfiguration never heals by waiting: exit immediately
                    // instead of spinning until maxRetry
                    LOG.log(java.util.logging.Level.SEVERE, "OpenSearch index bootstrap configuration error: aborting", e);

                    return;
                } catch (Exception e) {
                    if (maxRetry != -1 && retryCounter >= maxRetry) {
                        // the last attempt carries the full exception for triage
                        LOG.log(java.util.logging.Level.SEVERE, "OpenSearch index bootstrap attempt " + retryCounter + " failed", e);
                    } else {
                        logErrorAndWait(retryCounter, e.getMessage());
                    }
                }
            }

            LOG.severe("OpenSearch index bootstrap failed after " + retryCounter + " attempts.");
        } finally {
            closeClient();
        }
    }

    private synchronized void closeClient() {
        if (client != null) {
            try {
                client.close();
            } catch (Exception e) {
                LOG.log(java.util.logging.Level.SEVERE, "Error closing the bootstrap OpenSearch client", e);
            } finally {
                client = null;
            }
        }
    }

    private void readConfig() {
        urls         = EmbeddedServerUtil.getConfig(CONFIG_URLS, "");
        protocol     = EmbeddedServerUtil.getConfig(CONFIG_PROTOCOL, "http");
        user         = EmbeddedServerUtil.getConfig(CONFIG_USER, "");
        password     = org.apache.ranger.audit.destination.OpenSearchAuditDestination.resolvePassword(
                EmbeddedServerUtil.getConfig(CONFIG_PASSWORD, ""),
                EmbeddedServerUtil.getConfig(CONFIG_PASSWORD_CREDENTIAL_FILE, ""),
                EmbeddedServerUtil.getConfig(CONFIG_PASSWORD_ALIAS, ""));
        port         = Integer.parseInt(EmbeddedServerUtil.getConfig(CONFIG_PORT, "9200"));
        index        = EmbeddedServerUtil.getConfig(CONFIG_INDEX, "ranger_audits");
        noOfShards   = Integer.parseInt(EmbeddedServerUtil.getConfig(CONFIG_SHARDS, "1"));
        noOfReplicas = Integer.parseInt(EmbeddedServerUtil.getConfig(CONFIG_REPLICAS, "1"));
        maxRetry     = Integer.parseInt(EmbeddedServerUtil.getConfig(CONFIG_MAX_RETRY, "30"));
        maxResultWindow = Integer.parseInt(EmbeddedServerUtil.getConfig(CONFIG_MAX_RESULT_WINDOW, "1000000"));
        timeInterval = Long.parseLong(EmbeddedServerUtil.getConfig(CONFIG_INTERVAL, "60000"));
        authType          = EmbeddedServerUtil.getConfig(CONFIG_AUTH_TYPE, "");
        kerberosPrincipal = EmbeddedServerUtil.getConfig(CONFIG_KRB_PRINCIPAL, "");
        kerberosKeytab    = EmbeddedServerUtil.getConfig(CONFIG_KRB_KEYTAB, "");
        kerberosStripPort            = Boolean.parseBoolean(EmbeddedServerUtil.getConfig(CONFIG_KRB_STRIP_PORT, "true"));
        kerberosUseCanonicalHostname = Boolean.parseBoolean(EmbeddedServerUtil.getConfig(CONFIG_KRB_USE_CANONICAL, "true"));
    }

    private void connect() {
        if (client != null) {
            return;
        }

        HttpHost[] hosts = Arrays.stream(urls.split(",")).map(String::trim).filter(h -> !h.isEmpty()).map(h -> new HttpHost(h, port, protocol)).toArray(HttpHost[]::new);

        RestClientBuilder builder = RestClient.builder(hosts);

        // the authentication.type is resolved exactly like the writer (including
        // the legacy password-points-to-keytab heuristic); explicit
        // kerberos.principal/kerberos.keytab select SPNEGO when the type does
        // not say otherwise, and an unknown explicit type aborts the bootstrap
        String requestedAuthType;

        try {
            requestedAuthType = org.apache.ranger.audit.destination.OpenSearchAuditDestination.resolveAuthType(authType, user, password);
        } catch (RuntimeException badAuthType) {
            throw new BootstrapConfigurationException("Audit authentication.type is invalid: bootstrap cannot start", badAuthType);
        }

        boolean explicitKerberos = StringUtils.isNotBlank(kerberosKeytab) || StringUtils.isNotBlank(kerberosPrincipal);

        String resolvedAuthType;

        if (AUTH_TYPE_KERBEROS.equals(requestedAuthType) || (StringUtils.isBlank(authType) && explicitKerberos)) {
            resolvedAuthType = AUTH_TYPE_KERBEROS;
        } else {
            resolvedAuthType = requestedAuthType;

            if (explicitKerberos) {
                LOG.warning("kerberos.principal/kerberos.keytab are set but authentication.type resolves to ["
                        + resolvedAuthType + "] - SPNEGO will not be used for the bootstrap");
            }
        }

        CredentialsProvider credentialsProvider = null;
        org.apache.http.config.Lookup<org.apache.http.auth.AuthSchemeProvider> authRegistry = null;

        if (AUTH_TYPE_KERBEROS.equals(resolvedAuthType)) {
            // password pointing to a keytab file remains the render contract;
            // explicit kerberos.* properties override user/password when set
            String keytabPath     = StringUtils.isNotBlank(kerberosKeytab) ? kerberosKeytab : password;
            String principal      = StringUtils.isNotBlank(kerberosPrincipal) ? kerberosPrincipal : user;
            boolean keytabFromKerberosProperty = StringUtils.isNotBlank(kerberosKeytab);

            if (StringUtils.isBlank(principal) || StringUtils.isBlank(keytabPath) || !new File(keytabPath).exists()) {
                // never put the keytab path itself into the message: when it
                // falls back to the password property, that value may be a
                // real Basic password rather than a file location
                String keytabSource = keytabFromKerberosProperty ? "kerberos.keytab" : "the password property (not a readable keytab file)";

                throw new BootstrapConfigurationException("Kerberos bootstrap is selected but the credentials are incomplete: principal ["
                        + principal + "], keytab source [" + keytabSource + "]", null);
            }

            credentialsProvider = org.apache.ranger.authorization.credutils.CredentialsProviderUtil.getKerberosCredentials(principal, keytabPath);
            authRegistry = org.apache.ranger.authorization.credutils.CredentialsProviderUtil.createSpnegoAuthSchemeRegistry(
                    kerberosStripPort, kerberosUseCanonicalHostname);

            LOG.info("Using Kerberos/SPNEGO authentication for OpenSearch bootstrap (principal: " + principal + ")");
        } else if ("basic".equals(resolvedAuthType)) {
            credentialsProvider = new BasicCredentialsProvider();
            credentialsProvider.setCredentials(AuthScope.ANY, new UsernamePasswordCredentials(user, password));
        }

        // credentials and the optional SPNEGO registry are applied together
        final org.apache.http.client.CredentialsProvider credentialsProviderFinal = credentialsProvider;
        final org.apache.http.config.Lookup<org.apache.http.auth.AuthSchemeProvider> authRegistryFinal = authRegistry;

        builder.setHttpClientConfigCallback(httpClientBuilder -> {
            if (credentialsProviderFinal != null) {
                httpClientBuilder.setDefaultCredentialsProvider(credentialsProviderFinal);

                if (authRegistryFinal != null) {
                    httpClientBuilder.setDefaultAuthSchemeRegistry(authRegistryFinal);
                }
            }

            return httpClientBuilder;
        });

        client = builder.build();
    }

    private boolean indexExists() throws IOException {
        Request request = new Request("HEAD", "/" + index);
        request.addParameter("ignore", "404");

        Response response = client.performRequest(request);

        return response.getStatusLine().getStatusCode() == 200;
    }

    private void createIndex() throws IOException {
        String schemaJson = loadSchemaFile();
        String body       = buildCreateIndexBody(schemaJson, noOfShards, noOfReplicas, maxResultWindow);

        Request request = new Request("PUT", "/" + index);

        request.setEntity(new NStringEntity(body, ContentType.APPLICATION_JSON));

        Response response = client.performRequest(request);
        String result = EntityUtils.toString(response.getEntity());

        if (response.getStatusLine().getStatusCode() >= 400) {
            throw new IOException("Failed to create index '" + index + "': " + result);
        }

        if (!isAcknowledged(result)) {
            throw new IOException("Index creation was not acknowledged: " + result);
        }

        LOG.info("Create index response: " + result);
    }

    /**
     * A create-index call counts as done only when the server acknowledged it for
     * both the cluster and the shards; an HTTP 2xx alone proves nothing.
     */
    static boolean isAcknowledged(String responseBody) throws java.io.IOException {
        com.fasterxml.jackson.databind.JsonNode root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(responseBody);

        return root.path("acknowledged").asBoolean(false) && root.path("shards_acknowledged").asBoolean(false);
    }

    private void updateMaxResultWindow() {
        try {
            Request request = new Request("PUT", "/" + index + "/_settings");

            request.setEntity(new NStringEntity("{\"index\":{\"max_result_window\":" + maxResultWindow + "}}", ContentType.APPLICATION_JSON));

            // RestClient throws a ResponseException on 4xx/5xx
            String result = EntityUtils.toString(client.performRequest(request).getEntity());

            LOG.info("Set index.max_result_window=" + maxResultWindow + " on index " + index + ". Response: " + result);
        } catch (Exception e) {
            // not fatal: the index is usable, only pages beyond the current window will fail
            LOG.warning("Unable to set index.max_result_window on index " + index + ". Reason: " + e);
        }
    }

    static String buildCreateIndexBody(String mappingsJson, int noOfShards, int noOfReplicas, int maxResultWindow) {
        return "{\"settings\":{\"number_of_shards\":" + noOfShards
                + ",\"number_of_replicas\":" + noOfReplicas
                + ",\"max_result_window\":" + maxResultWindow
                + ",\"analysis\":{\"normalizer\":{\"" + KEY_LOWER_CASE_NORMALIZER + "\":{\"type\":\"custom\",\"filter\":[\"lowercase\"]}}}"
                + "},\"mappings\":" + mappingsJson + "}";
    }

    private String loadSchemaFile() throws IOException {
        String jarLocation;

        try {
            jarLocation = this.getClass().getProtectionDomain().getCodeSource().getLocation().toURI().getPath();
        } catch (Exception e) {
            throw new IOException("Cannot determine Ranger home directory", e);
        }

        String rangerHomeDir = new File(jarLocation).getParentFile().getParentFile().getParentFile().getPath();
        String schemaPath    = Paths.get(rangerHomeDir, "contrib", "opensearch_for_audit_setup", "conf", SCHEMA_FILE_NAME).toString();

        File schemaFile = new File(schemaPath);

        if (!schemaFile.exists()) {
            throw new IOException("OpenSearch schema file not found: " + schemaPath);
        }

        return new String(Files.readAllBytes(Paths.get(schemaPath)), java.nio.charset.StandardCharsets.UTF_8);
    }

    private void logErrorAndWait(int retryCounter, String message) {
        int attemptsLeft = maxRetry == -1 ? -1 : maxRetry - retryCounter;

        LOG.severe("Error during OpenSearch bootstrap. [retrying after " + timeInterval
                + " ms]. Attempts left: " + attemptsLeft + ". Error: " + message);

        try {
            Thread.sleep(timeInterval);
        } catch (InterruptedException e) {
            LOG.warning("OpenSearch bootstrap thread interrupted");

            Thread.currentThread().interrupt();
        }
    }
}
