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

package org.apache.ranger.opensearch;

import org.apache.commons.lang3.StringUtils;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthSchemeProvider;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.config.Lookup;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.ranger.audit.destination.OpenSearchAuditDestination;
import org.apache.ranger.authorization.credutils.CredentialsProviderUtil;
import org.apache.ranger.authorization.credutils.kerberos.KerberosCredentialsProvider;
import org.apache.ranger.common.PropertiesUtil;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.security.auth.Subject;

import java.security.PrivilegedActionException;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

@Component
public class OpenSearchMgr {
    private static final Logger LOG = LoggerFactory.getLogger(OpenSearchMgr.class);

    private static final String CONFIG_PREFIX              = OpenSearchAuditDestination.CONFIG_PREFIX;
    private static final String CONFIG_URLS                = OpenSearchAuditDestination.CONFIG_URLS;
    private static final String CONFIG_PORT                = OpenSearchAuditDestination.CONFIG_PORT;
    private static final String CONFIG_PROTOCOL            = OpenSearchAuditDestination.CONFIG_PROTOCOL;
    private static final String CONFIG_USER                = OpenSearchAuditDestination.CONFIG_USER;
    private static final String CONFIG_PASSWORD            = OpenSearchAuditDestination.CONFIG_PASSWORD;
    private static final String CONFIG_PASSWORD_CREDENTIAL_FILE = OpenSearchAuditDestination.CONFIG_PASSWORD_CREDENTIAL_FILE;
    private static final String CONFIG_PASSWORD_ALIAS          = OpenSearchAuditDestination.CONFIG_PASSWORD_ALIAS;
    private static final String CONFIG_INDEX               = OpenSearchAuditDestination.CONFIG_INDEX;
    private static final String CONFIG_AUTH_TYPE           = OpenSearchAuditDestination.CONFIG_AUTH_TYPE;
    private static final String CONFIG_KERBEROS_PRINCIPAL  = OpenSearchAuditDestination.CONFIG_KERBEROS_PRINCIPAL;
    private static final String CONFIG_KERBEROS_KEYTAB     = OpenSearchAuditDestination.CONFIG_KERBEROS_KEYTAB;
    private static final String CONFIG_KERBEROS_STRIP_PORT = OpenSearchAuditDestination.CONFIG_KERBEROS_STRIP_PORT;
    private static final String CONFIG_KERBEROS_USE_CANONICAL = OpenSearchAuditDestination.CONFIG_KERBEROS_USE_CANONICAL;

    private static final long REFRESH_BACKOFF_NANOS = TimeUnit.SECONDS.toNanos(5);

    volatile RestClient client;
    private volatile String      index = "ranger_audits";
    volatile Subject             subject;
    String                       loginPrincipal;
    String                       loginKeytab;
    KerberosCredentialsProvider kerberosProvider;

    // guarded by this: a failed refresh is not retried before the backoff passes
    private boolean refreshFailed;
    private long    refreshFailureNanos;

    /**
     * Returns the reader client, refreshing the Kerberos identity on the way:
     * a ticket that is missing, unreadable, at or past its renewal window is
     * replaced by a fresh keytab login whose credential is installed into the
     * provider the client already holds. The client itself lives as long as the manager.
     */
    public RestClient getClient() {
        RestClient me = client;

        if (me == null) {
            return connect();
        }

        Subject current = subject;

        if (current == null || loginPrincipal == null) {
            return me;
        }

        // ticketDue() treats a missing or unreadable ticket as due
        if (!CredentialsProviderUtil.ticketDue(current, System.currentTimeMillis())) {
            return me;
        }

        return refresh(me, current);
    }

    long monotonicTime() {
        return System.nanoTime();
    }

    private boolean withinRefreshBackoff() {
        return refreshFailed && monotonicTime() - refreshFailureNanos < REFRESH_BACKOFF_NANOS;
    }

    /**
     * One refresh for the state a caller observed. A thread that lost the race
     * to another refresh gets the winner's result instead of logging in again,
     * and the threads behind a failed refresh leave without a new login attempt.
     * The fresh subject is published only after its credential is installed.
     * A failed refresh keeps the previous identity, which may still be usable
     * inside the renewal window and fails with 401 once its ticket is gone.
     */
    synchronized RestClient refresh(RestClient seen, Subject seenSubject) {
        // the client lives as long as the manager, only the identity can change
        if (subject != seenSubject) {
            return seen;
        }

        if (withinRefreshBackoff()) {
            return seen;
        }

        try {
            Subject fresh = kerberosLogin(loginPrincipal, loginKeytab);

            kerberosInstall(fresh, loginPrincipal, kerberosProvider);

            subject = fresh;
        } catch (PrivilegedActionException | RuntimeException e) {
            refreshFailed     = true;
            refreshFailureNanos = monotonicTime();

            LOG.error("Kerberos credential refresh failed, keeping the previous credential", e);
        }

        return seen;
    }

    synchronized RestClient connect() {
        RestClient me = client;

        if (me == null) {
            me = client = buildClient();
        }

        return me;
    }

    /**
     * Logs in and builds a client from the current configuration. The identity
     * fields are published only when the client is built.
     */
    RestClient buildClient() {
        String urls     = PropertiesUtil.getProperty(CONFIG_PREFIX + "." + CONFIG_URLS);
        String protocol = PropertiesUtil.getProperty(CONFIG_PREFIX + "." + CONFIG_PROTOCOL, "http");

        if (urls != null) {
            urls = urls.trim();
        }

        if (StringUtils.isBlank(urls) || "NONE".equalsIgnoreCase(urls)) {
            LOG.warn("OpenSearch URLs not configured or set to NONE");

            return null;
        }

        String user     = PropertiesUtil.getProperty(CONFIG_PREFIX + "." + CONFIG_USER, "");
        String password = OpenSearchAuditDestination.resolvePassword(
                PropertiesUtil.getProperty(CONFIG_PREFIX + "." + CONFIG_PASSWORD, ""),
                PropertiesUtil.getProperty(CONFIG_PREFIX + "." + CONFIG_PASSWORD_CREDENTIAL_FILE, ""),
                PropertiesUtil.getProperty(CONFIG_PREFIX + "." + CONFIG_PASSWORD_ALIAS, ""));
        String newIndex = PropertiesUtil.getProperty(CONFIG_PREFIX + "." + CONFIG_INDEX, "ranger_audits");

        String authType          = PropertiesUtil.getProperty(CONFIG_PREFIX + "." + CONFIG_AUTH_TYPE, "");
        String kerberosPrincipal = PropertiesUtil.getProperty(CONFIG_PREFIX + "." + CONFIG_KERBEROS_PRINCIPAL, "");
        String kerberosKeytab    = PropertiesUtil.getProperty(CONFIG_PREFIX + "." + CONFIG_KERBEROS_KEYTAB, "");
        boolean kerberosStripPort            = PropertiesUtil.getBooleanProperty(CONFIG_PREFIX + "." + CONFIG_KERBEROS_STRIP_PORT, true);
        boolean kerberosUseCanonicalHostname = PropertiesUtil.getBooleanProperty(CONFIG_PREFIX + "." + CONFIG_KERBEROS_USE_CANONICAL, true);

        try {
            int port = Integer.parseInt(PropertiesUtil.getProperty(CONFIG_PREFIX + "." + CONFIG_PORT, "9200"));

            LOG.info("Initializing OpenSearch connection: User:{}, {}://{}:{}/{}", user, protocol, urls, port, newIndex);

            String resolvedAuthType = OpenSearchAuditDestination.resolveEffectiveAuthType(authType, user, password, kerberosPrincipal, kerberosKeytab);
            CredentialsProvider credentialsProvider = null;
            Lookup<AuthSchemeProvider> authRegistry = null;
            Subject            freshSubject   = null;
            String             freshPrincipal = null;
            String             freshKeytab    = null;
            KerberosCredentialsProvider freshProvider = null;

            if (OpenSearchAuditDestination.AUTH_TYPE_KERBEROS.equals(resolvedAuthType)) {
                freshPrincipal = OpenSearchAuditDestination.isConfigured(kerberosPrincipal) ? kerberosPrincipal : user;
                freshKeytab    = OpenSearchAuditDestination.isConfigured(kerberosKeytab) ? kerberosKeytab : password;
                freshSubject   = kerberosLogin(freshPrincipal, freshKeytab);
                freshProvider  = CredentialsProviderUtil.buildProvider(freshSubject, freshPrincipal);
                credentialsProvider = freshProvider;
                authRegistry = CredentialsProviderUtil.createSpnegoAuthSchemeRegistry(kerberosStripPort, kerberosUseCanonicalHostname);
            } else if (OpenSearchAuditDestination.AUTH_TYPE_BASIC.equals(resolvedAuthType)) {
                CredentialsProvider basic = new BasicCredentialsProvider();

                basic.setCredentials(AuthScope.ANY, new UsernamePasswordCredentials(user, password));

                credentialsProvider = basic;
            }

            RestClient me = buildRestClientBuilder(urls, protocol, port, credentialsProvider, authRegistry).build();

            subject          = freshSubject;
            loginPrincipal   = freshPrincipal;
            loginKeytab      = freshKeytab;
            kerberosProvider = freshProvider;
            index            = newIndex;

            return me;
        } catch (PrivilegedActionException | RuntimeException e) {
            LOG.error("Cannot connect to OpenSearch: {}://{}", protocol, urls, e);

            return null;
        }
    }

    String getIndex() {
        return index;
    }

    void setIndex(String index) {
        this.index = index;
    }

    Subject kerberosLogin(String principal, String keytab) throws PrivilegedActionException {
        return CredentialsProviderUtil.login(principal, keytab);
    }

    void kerberosInstall(Subject fresh, String principal, KerberosCredentialsProvider provider) {
        CredentialsProviderUtil.installCredential(fresh, principal, provider);
    }

    public static RestClientBuilder buildRestClientBuilder(String urls, String protocol, String user, String password, int port) {
        return buildRestClientBuilder(urls, protocol, user, password, port, "", "", "");
    }

    public static RestClientBuilder buildRestClientBuilder(String urls, String protocol, String user, String password, int port, String authType, String kerberosPrincipal, String kerberosKeytab) {
        HttpHost[] hosts = Arrays.stream(urls.split(",")).map(String::trim).filter(h -> !h.isEmpty()).map(h -> new HttpHost(h, port, protocol)).toArray(HttpHost[]::new);

        RestClientBuilder builder = RestClient.builder(hosts);

        String resolvedAuthType = OpenSearchAuditDestination.resolveEffectiveAuthType(authType, user, password, kerberosPrincipal, kerberosKeytab);

        if (OpenSearchAuditDestination.AUTH_TYPE_KERBEROS.equals(resolvedAuthType)) {
            String principal = OpenSearchAuditDestination.isConfigured(kerberosPrincipal) ? kerberosPrincipal : user;
            String keytab    = OpenSearchAuditDestination.isConfigured(kerberosKeytab) ? kerberosKeytab : password;

            KerberosCredentialsProvider credentialsProvider = CredentialsProviderUtil.getKerberosCredentials(principal, keytab);
            Lookup<AuthSchemeProvider> authRegistry = CredentialsProviderUtil.createSpnegoAuthSchemeRegistry();

            builder.setHttpClientConfigCallback(httpClientBuilder -> {
                httpClientBuilder.setDefaultCredentialsProvider(credentialsProvider);
                httpClientBuilder.setDefaultAuthSchemeRegistry(authRegistry);
                return httpClientBuilder;
            });
        } else if (OpenSearchAuditDestination.AUTH_TYPE_BASIC.equals(resolvedAuthType)) {
            CredentialsProvider credentialsProvider = new BasicCredentialsProvider();
            credentialsProvider.setCredentials(AuthScope.ANY, new UsernamePasswordCredentials(user, password));

            builder.setHttpClientConfigCallback(httpClientBuilder -> {
                httpClientBuilder.setDefaultCredentialsProvider(credentialsProvider);
                return httpClientBuilder;
            });
        }

        return builder;
    }

    private static RestClientBuilder buildRestClientBuilder(String urls, String protocol, int port,
                                                            CredentialsProvider credentialsProvider, Lookup<AuthSchemeProvider> authRegistry) {
        HttpHost[] hosts = Arrays.stream(urls.split(",")).map(String::trim).filter(h -> !h.isEmpty()).map(h -> new HttpHost(h, port, protocol)).toArray(HttpHost[]::new);

        RestClientBuilder builder = RestClient.builder(hosts);

        final CredentialsProvider providerFinal    = credentialsProvider;
        final Lookup<AuthSchemeProvider> registryFinal = authRegistry;

        builder.setHttpClientConfigCallback(httpClientBuilder -> {
            if (providerFinal != null) {
                httpClientBuilder.setDefaultCredentialsProvider(providerFinal);

                if (registryFinal != null) {
                    httpClientBuilder.setDefaultAuthSchemeRegistry(registryFinal);
                }
            }

            return httpClientBuilder;
        });

        return builder;
    }
}
