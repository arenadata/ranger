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

package org.apache.ranger.audit.destination;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.lang3.StringUtils;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthSchemeProvider;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.Credentials;
import org.apache.http.auth.KerberosCredentials;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.config.AuthSchemes;
import org.apache.http.config.Lookup;
import org.apache.http.entity.ContentType;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.nio.entity.NStringEntity;
import org.apache.http.util.EntityUtils;
import org.apache.ranger.audit.model.AuditEventBase;
import org.apache.ranger.audit.model.AuthzAuditEvent;
import org.apache.ranger.audit.provider.MiscUtil;
import org.apache.ranger.authorization.credutils.CredentialsProviderUtil;
import org.apache.ranger.authorization.credutils.kerberos.KerberosCredentialsProvider;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.RestClient;
import org.elasticsearch.client.RestClientBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.PrivilegedActionException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TimeZone;
import java.util.UUID;
import java.util.List;

import javax.security.auth.Subject;

public class OpenSearchAuditDestination extends AuditDestination {
    private static final Logger LOG = LoggerFactory.getLogger(OpenSearchAuditDestination.class);

    public static final String CONFIG_PREFIX              = "ranger.audit.opensearch";
    public static final String CONFIG_URLS                = "urls";
    public static final String CONFIG_PORT                = "port";
    public static final String CONFIG_USER                = "user";
    public static final String CONFIG_PASSWORD            = "password";
    public static final String CONFIG_PASSWORD_CREDENTIAL_FILE = "password.credential.file";
    public static final String CONFIG_PASSWORD_ALIAS      = "password.alias";
    public static final String CONFIG_PROTOCOL            = "protocol";
    public static final String CONFIG_INDEX               = "index";
    public static final String CONFIG_AUTH_TYPE           = "authentication.type";
    public static final String CONFIG_KERBEROS_PRINCIPAL  = "kerberos.principal";
    public static final String CONFIG_KERBEROS_KEYTAB     = "kerberos.keytab";
    public static final String CONFIG_KERBEROS_STRIP_PORT = "kerberos.strip.port";
    public static final String CONFIG_KERBEROS_USE_CANONICAL = "kerberos.use.canonical.hostname";
    public static final String DEFAULT_INDEX              = "ranger_audits";

    public static final String AUTH_TYPE_KERBEROS = "kerberos";
    public static final String AUTH_TYPE_BASIC    = "basic";
    public static final String AUTH_TYPE_NONE     = "none";

    private static final ObjectMapper                  MAPPER      = new ObjectMapper();
    private static final ThreadLocal<SimpleDateFormat> DATE_FORMAT = ThreadLocal.withInitial(() -> {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'");

        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));

        return sdf;
    });

    private volatile RestClient client;

    private static final long KERBEROS_REFRESH_BACKOFF_NANOS = 60_000_000_000L;

    long kerberosRefreshBackoffNanos = KERBEROS_REFRESH_BACKOFF_NANOS;

    private volatile KerberosCredentialsProvider kerberosProvider;
    private volatile Subject                     kerberosSubject;
    private volatile String                      kerberosEffectivePrincipal;
    private volatile String                      kerberosEffectiveKeytab;
    private volatile boolean                     kerberosStopped;
    private long                                 kerberosLastLoginAttemptNanos;

    private String index;
    private String user;
    private String password;
    private String protocol;
    private String urls;
    private int    port;
    private String authType;
    private String kerberosPrincipal;
    private String kerberosKeytab;
    private boolean kerberosStripPort = true;
    private boolean kerberosUseCanonicalHostname = true;

    public OpenSearchAuditDestination() {
        propPrefix = CONFIG_PREFIX;
    }

    @Override
    public void init(Properties props, String propPrefix) {
        super.init(props, propPrefix);

        this.urls     = MiscUtil.getStringProperty(props, propPrefix + "." + CONFIG_URLS, "localhost");
        this.port     = MiscUtil.getIntProperty(props, propPrefix + "." + CONFIG_PORT, 9200);
        this.protocol = MiscUtil.getStringProperty(props, propPrefix + "." + CONFIG_PROTOCOL, "http");
        this.user     = MiscUtil.getStringProperty(props, propPrefix + "." + CONFIG_USER, "");
        this.password = resolvePassword(MiscUtil.getStringProperty(props, propPrefix + "." + CONFIG_PASSWORD, ""),
                                         MiscUtil.getStringProperty(props, propPrefix + "." + CONFIG_PASSWORD_CREDENTIAL_FILE, ""),
                                         MiscUtil.getStringProperty(props, propPrefix + "." + CONFIG_PASSWORD_ALIAS, ""));
        this.index    = MiscUtil.getStringProperty(props, propPrefix + "." + CONFIG_INDEX, DEFAULT_INDEX);

        this.authType          = MiscUtil.getStringProperty(props, propPrefix + "." + CONFIG_AUTH_TYPE, "");
        this.kerberosPrincipal = MiscUtil.getStringProperty(props, propPrefix + "." + CONFIG_KERBEROS_PRINCIPAL, "");
        this.kerberosKeytab    = MiscUtil.getStringProperty(props, propPrefix + "." + CONFIG_KERBEROS_KEYTAB, "");
        this.kerberosStripPort = MiscUtil.getBooleanProperty(props, propPrefix + "." + CONFIG_KERBEROS_STRIP_PORT, true);
        this.kerberosUseCanonicalHostname = MiscUtil.getBooleanProperty(props, propPrefix + "." + CONFIG_KERBEROS_USE_CANONICAL, true);

        LOG.info("OpenSearchAuditDestination.init(): urls={}, port={}, index={}", urls, port, index);

        getClient();
    }

    @Override
    public void stop() {
        // one monitor for stop and getClient: a stop racing an in-flight client
        // build waits for the build to finish and still closes the published
        // client (a close outside the monitor could miss a just-published one)
        synchronized (this) {
            kerberosStopped = true;

            logStatus();

            if (client != null) {
                try {
                    client.close();
                } catch (Exception e) {
                    LOG.error("Error closing OpenSearch client", e);
                }
            }

            disposeKerberosCredential();
        }
    }

    @Override
    public void flush() {
    }

    @Override
    public boolean log(Collection<AuditEventBase> events) {
        if (events == null || events.isEmpty()) {
            return true;
        }

        RestClient currentClient = getClient();

        if (currentClient == null) {
            LOG.error("OpenSearch client is null. Cannot write audit events.");

            addDeferredCount(events.size());

            return false;
        }

        if (kerberosEffectivePrincipal != null) {
            try {
                refreshKerberosCredentials();
            } catch (Throwable t) {
                // the refresh must never escape log(): the spool treats an
                // exception from sendEvent as a delivered batch
                LOG.error("Kerberos credential refresh failed unexpectedly", t);
            }

            if (kerberosProvider == null || !kerberosProvider.hasCredential()) {
                // do not send without the configured identity: an anonymous write
                // could be accepted, and a 401 write would only defer anyway
                addDeferredCount(events.size());
                logError("Kerberos credential is not available yet: deferring the batch", (Object) null);

                return false;
            }
        }

        List<AuditEventBase> eventList = new ArrayList<>(events);
        String               bulk;

        try {
            StringBuilder payload = new StringBuilder();

            for (AuditEventBase event : eventList) {
                AuthzAuditEvent     auditEvent = (AuthzAuditEvent) event;
                Map<String, Object> doc        = toDoc(auditEvent);
                String              id         = resolveEventId(auditEvent);

                doc.put("id", id);

                Map<String, Object> indexProps = new HashMap<>();

                indexProps.put("_index", index);
                indexProps.put("_id", id);

                payload.append(MAPPER.writeValueAsString(Map.of("index", indexProps))).append('\n');
                payload.append(MAPPER.writeValueAsString(doc)).append('\n');
            }

            bulk = payload.toString();
        } catch (Exception ex) {
            addFailedCount(eventList.size());
            logFailedEvent(eventList, ex);

            return false;
        }

        boolean ret = false;

        try {
            Request request = new Request("POST", "/_bulk");

            request.setEntity(new NStringEntity(bulk, ContentType.create("application/x-ndjson", StandardCharsets.UTF_8)));

            Response response   = performBulk(currentClient, request);
            int      statusCode = response.getStatusLine().getStatusCode();

            if (statusCode >= 400) {
                addDeferredCount(eventList.size());
                logError("OpenSearch bulk request failed: HTTP " + statusCode, (Object) null);
            } else {
                ret = handleBulkResponse(EntityUtils.toString(response.getEntity()), eventList);
            }
        } catch (Throwable t) {
            addDeferredCount(eventList.size());
            logError("Failed to write audit events to OpenSearch", t);
        }

        return ret;
    }

    public boolean isAsync() {
        return true;
    }

    /**
     * Keeps the Kerberos credential usable across ticket expiry: the SPNEGO
     * credential is built once when the client is created, so without this hook
     * every write after the ticket expires fails with 401 and the batch defers
     * forever. Every actual login attempt (including failed ones) is recorded
     * against the backoff window on a monotonic clock; a young healthy ticket
     * returns without consuming that budget. Never throws — a failed login or
     * credential build recovers on a later attempt, and until the credential is
     * installed `log()` defers the batch instead of sending.
     */
    private synchronized void refreshKerberosCredentials() {
        if (kerberosStopped || kerberosEffectivePrincipal == null || kerberosEffectiveKeytab == null) {
            return;
        }

        long now = System.nanoTime();

        // cheap gate first: a young healthy ticket needs nothing and must not
        // consume the backoff budget
        if (kerberosProvider != null && kerberosProvider.hasCredential()
                && !CredentialsProviderUtil.ticketDue(kerberosSubject, System.currentTimeMillis())) {
            return;
        }

        if (now - kerberosLastLoginAttemptNanos < kerberosRefreshBackoffNanos) {
            return;
        }

        kerberosLastLoginAttemptNanos = now;

        try {
            Subject fresh = kerberosLogin(kerberosEffectivePrincipal, kerberosEffectiveKeytab);

            kerberosInstall(fresh, kerberosEffectivePrincipal, kerberosProvider);

            // publish only after the credential is installed: a successful login
            // with a failed credential build must not make the state look usable
            kerberosSubject = fresh;
        } catch (PrivilegedActionException | RuntimeException e) {
            LOG.error("Kerberos login failed for principal {}: writes defer until a later attempt",
                    kerberosEffectivePrincipal, e);
        }
    }

    /**
     * Seam for tests and for the JAAS/keytab login itself. Throws when the
     * login fails; the credential is NOT installed in that case.
     */
    protected Subject kerberosLogin(String principal, String keytab) throws PrivilegedActionException {
        return CredentialsProviderUtil.login(principal, keytab);
    }

    /**
     * Seam for tests and for the GSS credential build/install itself. Throws
     * when the credential cannot be built; the caller must not publish the
     * subject in that case.
     */
    protected void kerberosInstall(Subject subject, String principal, KerberosCredentialsProvider provider) {
        CredentialsProviderUtil.installCredential(subject, principal, provider);
    }

    protected Response performBulk(RestClient client, Request request) throws Exception {
        return client.performRequest(request);
    }

    boolean kerberosCredentialReady() {
        return kerberosProvider != null && kerberosProvider.hasCredential();
    }

    private void disposeKerberosCredential() {
        if (kerberosProvider == null) {
            return;
        }

        try {
            Credentials creds = kerberosProvider.getCredentials(new AuthScope(AuthScope.ANY_HOST, AuthScope.ANY_PORT, AuthScope.ANY_REALM, AuthSchemes.SPNEGO));

            if (creds instanceof KerberosCredentials) {
                ((KerberosCredentials) creds).getGSSCredential().dispose();
            }
        } catch (Throwable t) {
            LOG.debug("Failed to dispose the Kerberos SPNEGO credential", t);
        } finally {
            // a disposed GSSCredential must never be handed to a new client
            kerberosProvider.clear();
        }
    }

    synchronized RestClient getClient() {
        if (client == null) {
            if (StringUtils.isBlank(urls) || "NONE".equalsIgnoreCase(urls)) {
                LOG.error("OpenSearch URLs not configured");

                return null;
            }

            HttpHost[]        hosts            = Arrays.stream(urls.split(",")).map(String::trim).filter(h -> !h.isEmpty()).map(h -> new HttpHost(h, port, protocol)).toArray(HttpHost[]::new);
            RestClientBuilder builder          = RestClient.builder(hosts);
            String            resolvedAuthType = resolveEffectiveAuthType(authType, user, password, kerberosPrincipal, kerberosKeytab);

            final CredentialsProvider kerberosProviderForClient;
            final Lookup<AuthSchemeProvider> kerberosAuthRegistry;
            final CredentialsProvider basicProviderForClient;

            if (AUTH_TYPE_KERBEROS.equals(resolvedAuthType)) {
                String principal = isConfigured(kerberosPrincipal) ? kerberosPrincipal : user;
                String keytab    = isConfigured(kerberosKeytab) ? kerberosKeytab : password;

                kerberosEffectivePrincipal = principal;
                kerberosEffectiveKeytab    = keytab;

                // the provider instance is bound to the client even when the first
                // login fails: refreshKerberosCredentials() then installs the
                // credential into THIS instance and recovery works on the same client
                final KerberosCredentialsProvider providerForClient = new KerberosCredentialsProvider();

                kerberosProvider = providerForClient;
                kerberosProviderForClient = providerForClient;
                basicProviderForClient    = null;

                try {
                    kerberosLastLoginAttemptNanos = System.nanoTime();

                    Subject fresh = kerberosLogin(principal, keytab);

                    kerberosInstall(fresh, principal, kerberosProvider);

                    // publish only after the credential is installed: a successful
                    // login with a failed credential build must not make the state
                    // look usable
                    kerberosSubject = fresh;
                } catch (PrivilegedActionException | RuntimeException e) {
                    LOG.error("Kerberos login failed for principal {}: writes defer until the login succeeds", principal, e);
                }

                kerberosAuthRegistry = CredentialsProviderUtil.createSpnegoAuthSchemeRegistry(kerberosStripPort,
                        kerberosUseCanonicalHostname);

                LOG.info("OpenSearch client configured with Kerberos authentication for principal: {}", principal);
            } else {
                kerberosProviderForClient = null;
                kerberosAuthRegistry      = null;

                if (AUTH_TYPE_BASIC.equals(resolvedAuthType)) {
                    final CredentialsProvider basic = new BasicCredentialsProvider();

                    basic.setCredentials(AuthScope.ANY, new UsernamePasswordCredentials(user, password));

                    basicProviderForClient = basic;

                    LOG.info("OpenSearch client configured with basic authentication for user: {}", user);
                } else {
                    basicProviderForClient = null;
                }
            }

            // credentials and the optional SPNEGO registry are applied together
            final CredentialsProvider basicProviderFinal = basicProviderForClient;
            final Lookup<AuthSchemeProvider> registryFinal = kerberosAuthRegistry;

            builder.setHttpClientConfigCallback(httpClientBuilder -> {
                if (kerberosProviderForClient != null) {
                    httpClientBuilder.setDefaultCredentialsProvider(kerberosProviderForClient);
                    httpClientBuilder.setDefaultAuthSchemeRegistry(registryFinal);
                } else if (basicProviderFinal != null) {
                    httpClientBuilder.setDefaultCredentialsProvider(basicProviderFinal);
                }

                return httpClientBuilder;
            });

            if (AUTH_TYPE_NONE.equals(resolvedAuthType)) {
                LOG.info("OpenSearch client configured without authentication");
            }

            client = builder.build();
        }

        return client;
    }

    public static boolean isConfigured(final String value) {
        return StringUtils.isNotBlank(value) && !"NONE".equalsIgnoreCase(value.trim());
    }

    /**
     * Returns the password a credential provider holds for the alias, or the
     * literal password property when nothing usable is stored. The provider is
     * a Hadoop credential store URL, so any scheme the classpath knows is
     * accepted here; an unknown scheme, a missing or blank alias or a
     * half-configured pair leaves the literal in place.
     */
    public static String resolvePassword(final String password, final String credentialFile, final String alias) {
        final String ret;

        if (isConfigured(credentialFile) && isConfigured(alias)) {
            String stored = MiscUtil.getCredentialString(credentialFile.trim(), alias.trim());

            if (StringUtils.isNotBlank(stored)) {
                ret = stored;
            } else {
                LOG.warn("no credential for alias {} in {}, the password property is used", alias, credentialFile);

                ret = password;
            }
        } else {
            if (isConfigured(credentialFile) || isConfigured(alias)) {
                LOG.warn("password.credential.file and password.alias are both needed, the password property is used");
            }

            ret = password;
        }

        return ret;
    }

    /**
     * Resolves the effective authentication scheme for this destination.
     * Explicit kerberos.principal/kerberos.keytab properties select Kerberos
     * when {@code authentication.type} does not say otherwise — without this
     * a fully property-driven Kerberos setup would silently send anonymous
     * writes. An explicit basic/none type wins over the properties, and an
     * unknown explicit type propagates the resolution failure.
     */
    public static String resolveEffectiveAuthType(final String authType, final String user, final String password,
                                                  final String kerberosPrincipal, final String kerberosKeytab) {
        String requestedAuthType = resolveAuthType(authType, user, password);
        boolean explicitKerberos = isConfigured(kerberosPrincipal) || isConfigured(kerberosKeytab);

        if (AUTH_TYPE_KERBEROS.equals(requestedAuthType) || (StringUtils.isBlank(authType) && explicitKerberos)) {
            return AUTH_TYPE_KERBEROS;
        }

        if (explicitKerberos) {
            LOG.warn("kerberos.principal/kerberos.keytab are set but authentication.type resolves to [{}] - SPNEGO will not be used", requestedAuthType);
        }

        return requestedAuthType;
    }

    /**
     * Resolves the authentication scheme. When {@code authentication.type} is set explicitly
     * ({@value AUTH_TYPE_KERBEROS}/{@value AUTH_TYPE_BASIC}/{@value AUTH_TYPE_NONE}) it is honored as-is.
     * When unset, the type is inferred for backward compatibility: a password pointing to an existing
     * keytab file selects Kerberos, a user+password pair selects basic auth, otherwise no authentication.
     */
    public static String resolveAuthType(final String authType, final String user, final String password) {
        if (StringUtils.isNotBlank(authType)) {
            String resolved = authType.trim().toLowerCase(Locale.ROOT);

            // an unknown explicit value must not silently degrade to anonymous
            // writes: the caller fails the destination init instead
            if (!AUTH_TYPE_KERBEROS.equals(resolved) && !AUTH_TYPE_BASIC.equals(resolved) && !AUTH_TYPE_NONE.equals(resolved)) {
                throw new IllegalArgumentException("Unsupported authentication.type [" + authType.trim()
                        + "]: expected kerberos, basic or none");
            }

            return resolved;
        }

        if (isConfigured(user) && isConfigured(password)) {
            if (password.contains("keytab") && new File(password).exists()) {
                return AUTH_TYPE_KERBEROS;
            }

            return AUTH_TYPE_BASIC;
        }

        return AUTH_TYPE_NONE;
    }

    Map<String, Object> toDoc(AuthzAuditEvent event) {
        Map<String, Object> doc = new HashMap<>();

        doc.put("id", event.getEventId());
        doc.put("access", event.getAccessType());
        doc.put("enforcer", event.getAclEnforcer());
        doc.put("agent", event.getAgentId());
        doc.put("repo", event.getRepositoryName());
        doc.put("sess", event.getSessionId());
        doc.put("reqUser", event.getUser());
        doc.put("reqData", event.getRequestData());
        doc.put("resource", event.getResourcePath());
        doc.put("cliIP", event.getClientIP());
        doc.put("logType", event.getLogType());
        doc.put("result", event.getAccessResult());
        doc.put("policy", event.getPolicyId());
        doc.put("repoType", event.getRepositoryType());
        doc.put("resType", event.getResourceType());
        doc.put("reason", event.getResultReason());
        doc.put("action", event.getAction());
        doc.put("evtTime", formatDate(event.getEventTime()));
        doc.put("seq_num", event.getSeqNum());
        doc.put("event_count", event.getEventCount());
        doc.put("event_dur_ms", event.getEventDurationMS());
        doc.put("tags", event.getTags());
        doc.put("cluster", event.getClusterName());
        doc.put("zoneName", event.getZoneName());
        doc.put("agentHost", event.getAgentHostname());
        doc.put("policyVersion", event.getPolicyVersion());

        return doc;
    }

    private static String formatDate(Date date) {
        return date != null ? DATE_FORMAT.get().format(date) : null;
    }

    /**
     * Returns the event id used as the document _id. For events without an id a UUID
     * is generated once and persisted back on the event, so retries (including
     * filespool replays) reuse the same id and re-indexing stays idempotent.
     */
    static String resolveEventId(AuthzAuditEvent event) {
        String id = event.getEventId();

        if (StringUtils.isBlank(id)) {
            id = UUID.randomUUID().toString();

            event.setEventId(id);
        }

        return id;
    }

    /**
     * Acknowledges a bulk request only when every action is explicitly successful.
     * Any item-level error defers the whole batch: the existing audit queue owns
     * the retry/drop policy, and stable event ids keep a replay idempotent.
     */
    boolean handleBulkResponse(String responseBody, List<? extends AuditEventBase> eventList) {
        try {
            JsonNode root;

            // a strict read: trailing content after the JSON document means the
            // body was mangled in transit and cannot be trusted
            try (JsonParser parser = MAPPER.getFactory().createParser(responseBody)) {
                parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
                root = parser.readValueAsTree();

                if (parser.nextToken() != null) {
                    throw new java.io.IOException("trailing content after the bulk response JSON");
                }
            }

            if (root == null || !root.isObject()) {
                throw new java.io.IOException("bulk response is not a JSON object");
            }

            JsonNode errorsNode = root.get("errors");
            JsonNode items      = root.get("items");

            if (errorsNode == null || !errorsNode.isBoolean()) {
                throw new java.io.IOException("bulk response is missing the boolean errors flag");
            }

            if (items == null || !items.isArray()) {
                throw new java.io.IOException("bulk response items is not a JSON array");
            }

            if (items.size() != eventList.size()) {
                throw new java.io.IOException("bulk response carries " + items.size()
                                              + " items for " + eventList.size() + " events");
            }

            boolean acknowledged = !errorsNode.booleanValue();

            if (acknowledged) {
                for (JsonNode item : items) {
                    if (!item.isObject() || item.size() != 1 || !item.has("index")) {
                        acknowledged = false;
                        break;
                    }

                    JsonNode action     = item.get("index");
                    JsonNode statusNode = action.get("status");
                    JsonNode errorNode  = action.get("error");
                    int      status     = statusNode != null && statusNode.isInt() ? statusNode.asInt() : 0;

                    if (!action.isObject() || status < 200 || status >= 300
                            || (errorNode != null && !errorNode.isNull())) {
                        acknowledged = false;
                        break;
                    }
                }
            }

            if (acknowledged) {
                addSuccessCount(eventList.size());

                return true;
            }
        } catch (Exception parseEx) {
            addDeferredCount(eventList.size());
            logError("Failed to validate OpenSearch bulk response", parseEx);

            return false;
        }

        addDeferredCount(eventList.size());
        logError("OpenSearch bulk response did not acknowledge every item: deferring the batch", (Object) null);

        return false;
    }
}
