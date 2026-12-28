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

import org.apache.ranger.authorization.credutils.kerberos.KerberosCredentialsProvider;
import org.elasticsearch.client.RestClient;
import org.junit.Test;

import javax.security.auth.Subject;
import javax.security.auth.kerberos.KerberosPrincipal;
import javax.security.auth.kerberos.KerberosTicket;
import java.io.IOException;
import java.net.InetAddress;
import java.security.PrivilegedActionException;
import java.util.Date;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.mockito.Mockito.mock;

public class OpenSearchMgrRefreshTest {
    private static final long DAY = TimeUnit.DAYS.toMillis(1);

    private static Subject withTicket(long startTime, long lifetime) throws IOException {
        long   endTime   = startTime + lifetime;
        Date   authTime  = new Date(startTime);
        Date   start     = new Date(startTime);
        Date   end       = new Date(endTime);
        Date   renewTill = new Date(endTime);

        KerberosTicket ticket = new KerberosTicket(new byte[] {1}, new KerberosPrincipal("user@REALM"),
                                                   new KerberosPrincipal("krbtgt/REALM@REALM"), new byte[] {2}, 0,
                                                   new boolean[9], authTime, start, end, renewTill,
                                                   new InetAddress[] {InetAddress.getLoopbackAddress()});

        Subject subject = new Subject();

        subject.getPrivateCredentials().add(ticket);

        return subject;
    }

    private static Subject youngTicket() throws IOException {
        return withTicket(System.currentTimeMillis() - DAY / 10, DAY);
    }

    private static Subject expiredTicket() throws IOException {
        return withTicket(System.currentTimeMillis() - 2 * DAY, DAY);
    }

    /**
     * Reader with the Kerberos seams replaced by counters: no login, no network.
     */
    private static class Reader extends OpenSearchMgr {
        int      logins;
        int      installs;
        boolean  failInstall;
        boolean  failLogin;
        Runnable beforeInstall;
        long     nanoTime = TimeUnit.HOURS.toNanos(5);

        Reader(RestClient initial, Subject subject) {
            client           = initial;
            this.subject     = subject;
            loginPrincipal   = "principal";
            loginKeytab      = "/tmp/keytab";
            kerberosProvider = new KerberosCredentialsProvider();
        }

        @Override
        Subject kerberosLogin(String principal, String keytab) throws PrivilegedActionException {
            logins++;

            if (failLogin) {
                throw new PrivilegedActionException(new IOException("KDC not reachable"));
            }

            try {
                return youngTicket();
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        void kerberosInstall(Subject fresh, String principal, KerberosCredentialsProvider provider) {
            installs++;

            if (beforeInstall != null) {
                beforeInstall.run();
            }

            if (failInstall) {
                throw new IllegalStateException("install failed");
            }
        }

        @Override
        long monotonicTime() {
            return nanoTime;
        }
    }

    private static Reader reader(RestClient initial, Subject subject) throws Exception {
        return new Reader(initial, subject != null ? subject : expiredTicket());
    }

    @Test
    public void testValidTicketReturnsTheSameClientWithoutLogin() throws Exception {
        RestClient initial = mock(RestClient.class);
        Reader     mgr     = reader(initial, youngTicket());

        assertSame(initial, mgr.getClient());
        assertEquals(0, mgr.logins);
    }

    @Test
    public void testExpiredTicketRefreshesTheSameClient() throws Exception {
        RestClient initial = mock(RestClient.class);
        Subject    before  = expiredTicket();
        Reader     mgr     = reader(initial, before);

        RestClient returned = mgr.getClient();

        assertSame("an expired ticket must not rebuild the client", initial, returned);
        assertEquals(1, mgr.logins);
        assertEquals(1, mgr.installs);
        assertNotSame("a successful install must publish the fresh subject", before, mgr.subject);
    }

    @Test
    public void testInstallSeesThePreviousSubjectPublished() throws Exception {
        RestClient    initial = mock(RestClient.class);
        final Subject before  = expiredTicket();
        final Reader  mgr     = reader(initial, before);

        mgr.beforeInstall = () -> assertSame("subject published before the credential install", before, mgr.subject);

        mgr.getClient();

        assertEquals(1, mgr.installs);
    }

    @Test
    public void testFailedInstallKeepsThePreviousSubjectAndTheClient() throws Exception {
        RestClient initial = mock(RestClient.class);
        Subject    before  = expiredTicket();
        Reader     mgr     = reader(initial, before);

        mgr.failInstall = true;

        assertSame(initial, mgr.getClient());
        assertSame("a failed install must not publish the fresh subject", before, mgr.subject);
    }

    @Test
    public void testFailedLoginIsRetriedOnlyAfterTheBackoff() throws Exception {
        RestClient initial = mock(RestClient.class);
        Reader     mgr     = reader(initial, null);

        mgr.failLogin = true;

        assertSame("a failed login must not fail the request at the client level", initial, mgr.getClient());
        assertEquals(1, mgr.logins);

        assertSame(initial, mgr.getClient());
        assertEquals("a failed login must not be retried on the next request", 1, mgr.logins);

        mgr.nanoTime += TimeUnit.MINUTES.toNanos(2);

        assertSame(initial, mgr.getClient());
        assertEquals("the login is retried once the backoff passed", 2, mgr.logins);
    }

    @Test
    public void testBackoffDoesNotApplyBeforeTheFirstFailure() throws Exception {
        RestClient initial = mock(RestClient.class);
        Reader     mgr     = reader(initial, null);

        // System.nanoTime() origin is arbitrary: a value "before" zero is legal
        mgr.nanoTime = -TimeUnit.HOURS.toNanos(1);

        assertSame(initial, mgr.getClient());
        assertEquals("no failure happened yet, so the refresh must run", 1, mgr.logins);
    }

    @Test
    public void testFailedInstallIsRetriedOnlyAfterTheBackoff() throws Exception {
        RestClient initial = mock(RestClient.class);
        Reader     mgr     = reader(initial, null);

        mgr.failInstall = true;

        mgr.getClient();

        assertSame(initial, mgr.getClient());
        assertEquals("a failed install must not be retried on the next request", 1, mgr.logins);
        assertEquals(1, mgr.installs);
    }

    @Test
    public void testBackoffBoundary() throws Exception {
        RestClient initial = mock(RestClient.class);
        Reader     mgr     = reader(initial, null);

        mgr.failLogin = true;
        mgr.nanoTime  = -TimeUnit.HOURS.toNanos(1);

        long failedAt = mgr.nanoTime;

        mgr.getClient();
        assertEquals(1, mgr.logins);

        mgr.nanoTime = failedAt + TimeUnit.SECONDS.toNanos(5) - 1;

        mgr.getClient();
        assertEquals("no retry one nanosecond before the backoff passes", 1, mgr.logins);

        mgr.nanoTime = failedAt + TimeUnit.SECONDS.toNanos(5);

        mgr.getClient();
        assertEquals("retried exactly at the backoff boundary", 2, mgr.logins);
    }

    @Test
    public void testTicketInRenewalWindowRefreshesTheSameClient() throws Exception {
        RestClient initial = mock(RestClient.class);
        Reader     mgr     = reader(initial, withTicket(System.currentTimeMillis() - DAY * 85 / 100, DAY));

        assertSame(initial, mgr.getClient());
        assertEquals(1, mgr.logins);
    }

    @Test
    public void testMissingTicketRefreshesTheSameClient() throws Exception {
        RestClient initial = mock(RestClient.class);
        Reader     mgr     = reader(initial, new Subject());

        assertSame(initial, mgr.getClient());
        assertEquals(1, mgr.logins);
    }

    @Test
    public void testRefreshSkippedWhenAnotherThreadAlreadyRefreshed() throws Exception {
        RestClient initial = mock(RestClient.class);
        Reader     mgr     = reader(initial, null);

        mgr.subject = youngTicket();

        RestClient returned = mgr.refresh(initial, expiredTicket());

        assertSame(initial, returned);
        assertEquals("a lost race must not log in again", 0, mgr.logins);
    }

    @Test
    public void testUnreadableTicketIsTreatedAsDue() throws Exception {
        RestClient initial = mock(RestClient.class);
        Subject    subject = youngTicket();

        for (KerberosTicket ticket : subject.getPrivateCredentials(KerberosTicket.class)) {
            ticket.destroy();
        }

        Reader mgr = reader(initial, subject);

        assertSame(initial, mgr.getClient());
        assertEquals(1, mgr.logins);
    }

    @Test
    public void testGetClientWithoutKerberosReturnsTheSameClient() throws Exception {
        RestClient initial = mock(RestClient.class);
        Reader     mgr     = reader(initial, null);

        mgr.subject = null;

        assertSame(initial, mgr.getClient());
        assertEquals(0, mgr.logins);
    }

    @Test
    public void testDefaultIndexAndSetter() {
        OpenSearchMgr mgr = new OpenSearchMgr();

        assertEquals("ranger_audits", mgr.getIndex());

        mgr.setIndex("custom");

        assertEquals("custom", mgr.getIndex());
    }
}
