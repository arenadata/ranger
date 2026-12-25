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

import org.apache.http.auth.KerberosCredentials;
import org.apache.ranger.audit.model.AuthzAuditEvent;
import org.apache.ranger.authorization.credutils.kerberos.KerberosCredentialsProvider;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.RestClient;
import org.junit.Test;

import java.security.PrivilegedActionException;

import javax.security.auth.Subject;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class OpenSearchAuditDestinationTest {

    @Test
    public void testResolveAuthTypeRejectsUnknownExplicitType() {
        try {
            OpenSearchAuditDestination.resolveAuthType("spnego", "user", "pass");

            fail("an unknown explicit authentication.type must not resolve silently into anonymous writes");
        } catch (IllegalArgumentException expected) {
            assertTrue("the error must name the offending value",
                       expected.getMessage().contains("spnego"));
        }
    }

    @Test
    public void testResolveEffectiveAuthTypeExplicitKerberosKeysSelectKerberos() {
        assertEquals("a fully property-driven kerberos setup must not degrade to anonymous writes",
                     "kerberos",
                     OpenSearchAuditDestination.resolveEffectiveAuthType("", "", "", "svc@REALM", "/keytabs/svc.keytab"));
    }

    @Test
    public void testResolveEffectiveAuthTypeExplicitBasicWinsOverKerberosKeys() {
        assertEquals("an explicit authentication.type=basic must win over the kerberos properties",
                     "basic",
                     OpenSearchAuditDestination.resolveEffectiveAuthType("basic", "user", "pass", "svc@REALM", "/keytabs/svc.keytab"));
    }

    @Test
    public void testHandleBulkResponseAllPermanentFailuresDeferTheBatch() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":true,\"items\":["
                      + "{\"index\":{\"status\":400,\"error\":{\"type\":\"illegal_argument_exception\",\"reason\":\"bad mapping\"}}},"
                      + "{\"index\":{\"status\":404,\"error\":{\"type\":\"index_not_found\",\"reason\":\"no index\"}}}]}";

        assertFalse("permanent item failures must not be acknowledged as a delivered batch",
                    dest.handleBulkResponse(body, createEvents("a", "b")));
        assertEquals(0, dest.getTotalSuccessCount());
        assertEquals(0, dest.getTotalFailedCount());
        assertEquals(2, dest.getTotalDeferredCount());
    }

    @Test
    public void testHandleBulkResponseRejectsItemsObject() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":false,\"items\":{\"index\":{\"status\":201}}}";

        assertFalse(dest.handleBulkResponse(body, createEvents("a")));
    }

    @Test
    public void testHandleBulkResponseRejectsTrailingContent() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":false,\"items\":[{\"index\":{\"status\":201}}]}{\"again\":1}";

        assertFalse(dest.handleBulkResponse(body, createEvents("a")));
    }

    @Test
    public void testHandleBulkResponseRejectsDuplicateErrorsKey() {
        String body = "{\"errors\":true,\"errors\":false,\"items\":[{\"index\":{\"status\":201}}]}";

        assertBatchDeferred(new OpenSearchAuditDestination(), body, "a");
    }

    @Test
    public void testHandleBulkResponseRejectsDuplicateIndexKey() {
        String body = "{\"errors\":false,\"items\":[{\"index\":{\"status\":400},\"index\":{\"status\":201}}]}";

        assertBatchDeferred(new OpenSearchAuditDestination(), body, "a");
    }

    @Test
    public void testHandleBulkResponseRejectsDuplicateStatusKey() {
        String body = "{\"errors\":false,\"items\":[{\"index\":{\"status\":400,\"status\":201}}]}";

        assertBatchDeferred(new OpenSearchAuditDestination(), body, "a");
    }

    @Test
    public void testHandleBulkResponseRejectsTwoActionItem() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":false,\"items\":[{\"index\":{\"status\":201},\"delete\":{\"status\":429}}]}";

        assertFalse(dest.handleBulkResponse(body, createEvents("a")));
    }

    @Test
    public void testHandleBulkResponseRejectsWrongAction() {
        String body = "{\"errors\":false,\"items\":[{\"delete\":{\"status\":200}}]}";

        assertBatchDeferred(new OpenSearchAuditDestination(), body, "a");
    }

    @Test
    public void testHandleBulkResponseRejectsNon2xxStatusesWithoutErrorField() {
        for (int status : new int[] {199, 300, 400}) {
            String body = "{\"errors\":false,\"items\":[{\"index\":{\"status\":" + status + "}}]}";

            assertBatchDeferred(new OpenSearchAuditDestination(), body, "a");
        }
    }

    private static AuthzAuditEvent createEvent(String eventId) {
        AuthzAuditEvent event = new AuthzAuditEvent();
        event.setEventId(eventId);
        event.setUser("u1");
        event.setAccessType("select");
        event.setEventTime(new java.util.Date(1796675013000L));
        event.setSeqNum(1L);
        event.setEventCount(1L);
        event.setEventDurationMS(0L);

        return event;
    }

    private static List<AuthzAuditEvent> createEvents(String... eventIds) {
        List<AuthzAuditEvent> events = new ArrayList<>();

        for (String eventId : eventIds) {
            events.add(createEvent(eventId));
        }

        return events;
    }

    private static void assertBatchDeferred(OpenSearchAuditDestination dest, String body, String... eventIds) {
        assertFalse(body, dest.handleBulkResponse(body, createEvents(eventIds)));
        assertEquals(0, dest.getTotalSuccessCount());
        assertEquals(0, dest.getTotalFailedCount());
        assertEquals(eventIds.length, dest.getTotalDeferredCount());
    }

    @Test
    public void testResolveEventIdGeneratesAndPersistsOnEvent() {
        AuthzAuditEvent event  = createEvent("");
        String           docId = OpenSearchAuditDestination.resolveEventId(event);

        assertNotNull("blank eventId must get a generated id", docId);
        assertFalse(docId.isEmpty());
        assertEquals("generated id must be persisted on the event for deterministic spool replay",
                     docId, event.getEventId());
    }

    @Test
    public void testResolveEventIdKeepsExistingValue() {
        AuthzAuditEvent event  = createEvent("my-event-id");
        String          docId = OpenSearchAuditDestination.resolveEventId(event);

        assertEquals("my-event-id", docId);
        assertSame("existing eventId must not be regenerated", "my-event-id", event.getEventId());
    }

    @Test
    public void testHandleBulkResponseCompleteSuccess() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":false,\"items\":[" +
                      "{\"index\":{\"status\":201}},{\"index\":{\"status\":201}}]}";

        assertTrue(dest.handleBulkResponse(body, createEvents("a", "b")));
        assertEquals(2, dest.getTotalSuccessCount());
        assertEquals(0, dest.getTotalFailedCount());
        assertEquals(0, dest.getTotalDeferredCount());
    }

    @Test
    public void testHandleBulkResponseErrorsTrueWithSuccessfulItemsIsNotConfirmed() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":true,\"items\":["
                      + "{\"index\":{\"status\":201}},{\"index\":{\"status\":201}}]}";

        assertFalse("the top-level errors flag must not be inverted or ignored",
                    dest.handleBulkResponse(body, createEvents("a", "b")));
        assertEquals(0, dest.getTotalSuccessCount());
        assertEquals(2, dest.getTotalDeferredCount());
    }

    @Test
    public void testHandleBulkResponseContradictoryErrorsFalseWith400IsNotConfirmed() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":false,\"items\":["
                      + "{\"index\":{\"status\":201}},"
                      + "{\"index\":{\"status\":400,\"error\":{\"reason\":\"bad mapping\"}}}]}";

        assertFalse("a non-2xx item must not be acknowledged even when errors is false",
                    dest.handleBulkResponse(body, createEvents("a", "b")));
        assertEquals(0, dest.getTotalSuccessCount());
        assertEquals(2, dest.getTotalDeferredCount());
    }

    @Test
    public void testHandleBulkResponseSuccessfulStatusWithErrorIsNotConfirmed() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":false,\"items\":["
                      + "{\"index\":{\"status\":201,\"error\":{\"reason\":\"unexpected\"}}}]}";

        assertFalse(dest.handleBulkResponse(body, createEvents("a")));
    }

    @Test
    public void testHandleBulkResponseMissingErrorsFieldIsNotConfirmed() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"items\":[{\"index\":{\"status\":201}},{\"index\":{\"status\":201}}]}";

        assertBatchDeferred(dest, body, "a", "b");
    }

    @Test
    public void testHandleBulkResponseNonBooleanErrorsIsDeferred() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"errors\":\"false\",\"items\":[" +
                      "{\"index\":{\"status\":201}},{\"index\":{\"status\":201}}]}";

        assertFalse("a non-boolean errors flag is a structurally untrustworthy body: "
                    + "the batch must defer, not fall back to per-item accounting",
                    dest.handleBulkResponse(body, createEvents("a", "b")));
    }

    @Test
    public void testHandleBulkResponseShortItemListIsDeferred() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":false,\"items\":[{\"index\":{\"status\":201}}]}";

        assertFalse("errors=false with fewer items than actions must not confirm",
                    dest.handleBulkResponse(body, createEvents("a", "b")));
    }

    @Test
    public void testHandleBulkResponse429ItemsDeferTheBatch() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":true,\"items\":[" +
                      "{\"index\":{\"status\":201}}," +
                      "{\"index\":{\"status\":429,\"error\":{\"type\":\"es_rejected_execution_exception\",\"reason\":\"rejected\"}}}]}";

        assertFalse("429 must leave the batch unacknowledged for the existing queue to handle",
                    dest.handleBulkResponse(body, createEvents("a", "b")));
    }

    @Test
    public void testHandleBulkResponseTransient5xxItemsDeferTheBatch() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();

        for (int status : new int[] {500, 502, 503, 504}) {
            String body = "{\"took\":1,\"errors\":true,\"items\":[" +
                          "{\"index\":{\"status\":201}}," +
                          "{\"index\":{\"status\":" + status + ",\"error\":{\"type\":\"unavailable_shards_exception\",\"reason\":\"unavailable\"}}}]}";

            assertFalse("item " + status + " is a transient server failure: the batch must defer",
                        dest.handleBulkResponse(body, createEvents("a", "b")));
        }
    }

    @Test
    public void testHandleBulkResponseContradictoryErrorsFalseWith429Defers() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":false,\"items\":[" +
                      "{\"index\":{\"status\":201}}," +
                      "{\"index\":{\"status\":429,\"error\":{\"reason\":\"rejected\"}}}]}";

        assertFalse("a contradictory errors:false response must not acknowledge a 429 item",
                    dest.handleBulkResponse(body, createEvents("a", "b")));
    }

    @Test
    public void testHandleBulkResponseShortErrorListDefers() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":true,\"items\":[{\"index\":{\"status\":201}}]}";

        assertFalse("a short item list leaves the tail unknown: the batch must defer",
                    dest.handleBulkResponse(body, createEvents("a", "b")));
    }

    @Test
    public void testHandleBulkResponseItemWithoutStatusDefers() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":false,\"items\":[" +
                      "{\"index\":{\"status\":201}}," +
                      "{\"index\":{}}]}";

        assertFalse("an item without an explicit status is an unknown outcome: the batch must defer",
                    dest.handleBulkResponse(body, createEvents("a", "b")));
    }

    @Test
    public void testHandleBulkResponseItemErrorsDeferWholeBatch() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":true,\"items\":["
                      + "{\"index\":{\"status\":201}},"
                      + "{\"index\":{\"status\":400,\"error\":{\"type\":\"illegal_argument_exception\",\"reason\":\"bad mapping\"}}}]}";

        assertFalse("a partial item failure must defer the whole batch for the existing queue to handle",
                    dest.handleBulkResponse(body, createEvents("a", "b")));
        assertEquals(0, dest.getTotalSuccessCount());
        assertEquals(0, dest.getTotalFailedCount());
        assertEquals(2, dest.getTotalDeferredCount());
    }

    @Test
    public void testHandleBulkResponseItemErrorsAllFailed() {
        OpenSearchAuditDestination dest = new OpenSearchAuditDestination();
        String body = "{\"took\":1,\"errors\":true,\"items\":[" +
                      "{\"index\":{\"status\":500,\"error\":{\"reason\":\"boom\"}}}," +
                      "{\"index\":{\"status\":429,\"error\":{\"reason\":\"rejected\"}}}]}";

        assertFalse(dest.handleBulkResponse(body, createEvents("a", "b")));
    }

    @Test
    public void testHandleBulkResponseMalformedBodyIsDeferred() {
        assertBatchDeferred(new OpenSearchAuditDestination(), "not-json", "a", "b");
    }

    @Test
    public void testKerberosGateDefersUntilCredentialInstalledOnTheSameClient() throws Exception {
        // the reviewer sequence: JAAS login fails -> no HTTP, no second login during
        // the backoff -> login + GSS install succeed -> the request is sent on the
        // same client instance
        final int[]        loginAttempts = {0};
        final int[]        installFails  = {1};
        final int[]        httpAttempts  = {0};
        final RestClient[] clientSeen    = {null};

        java.util.Properties props = new java.util.Properties();
        props.setProperty("ranger.audit.opensearch.urls", "localhost");
        props.setProperty("ranger.audit.opensearch.authentication.type", "kerberos");
        props.setProperty("ranger.audit.opensearch.kerberos.principal", "user@REALM");
        props.setProperty("ranger.audit.opensearch.kerberos.keytab", "/dev/null");

        OpenSearchAuditDestination dest = new OpenSearchAuditDestination() {
            @Override
            protected Subject kerberosLogin(String principal, String keytab) throws PrivilegedActionException {
                loginAttempts[0]++;

                if (loginAttempts[0] == 1) {
                    // first attempt fails; the second one succeeds
                    throw new PrivilegedActionException(null);
                }

                return new Subject();
            }

            @Override
            protected void kerberosInstall(Subject subject, String principal, KerberosCredentialsProvider provider) {
                if (installFails[0] > 0) {
                    installFails[0]--;

                    throw new RuntimeException("gss credential build fails on the first attempt");
                }

                provider.setSpnegoCredentials(new KerberosCredentials(null));
            }

            @Override
            protected Response performBulk(RestClient client, Request request) throws Exception {
                httpAttempts[0]++;

                if (clientSeen[0] == null) {
                    clientSeen[0] = client;
                }

                throw new java.io.IOException("no real http in the test");
            }
        };

        dest.init(props, "ranger.audit.opensearch");

        try {
            // first write: the gate is closed (failed login) -> deferred, no HTTP,
            // and the immediate retry must not fire a second login (backoff)
            assertFalse(dest.log(new ArrayList<>(createEvents("a", "b"))));
            assertEquals("failed login attempt must be the only one during the backoff",
                         1, loginAttempts[0]);
            assertEquals("no HTTP while the kerberos credential is not installed",
                         0, httpAttempts[0]);

            dest.kerberosRefreshBackoffNanos = 0;

            // second write: login succeeds but the GSS install fails -> deferred, no HTTP
            assertFalse(dest.log(new ArrayList<>(createEvents("c", "d"))));
            assertEquals(2, loginAttempts[0]);
            assertEquals(0, httpAttempts[0]);

            // third write: login + install succeed -> the gate opens, HTTP is attempted
            assertFalse(dest.log(new ArrayList<>(createEvents("e", "f"))));
            assertEquals(3, loginAttempts[0]);
            assertEquals("the request must be attempted on the same client after recovery",
                         1, httpAttempts[0]);
            assertTrue("the recovered credential must be visible to the client provider",
                       dest.kerberosCredentialReady());
            assertSame("recovery must reuse the client the provider is bound to",
                       clientSeen[0], dest.getClient());
        } finally {
            dest.stop();
        }
    }
}
