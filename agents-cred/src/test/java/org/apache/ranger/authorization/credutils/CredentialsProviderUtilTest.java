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

package org.apache.ranger.authorization.credutils;

import org.apache.http.auth.AuthScheme;
import org.apache.http.client.config.AuthSchemes;
import org.apache.http.impl.auth.SPNegoScheme;
import org.ietf.jgss.GSSName;
import org.ietf.jgss.Oid;
import org.junit.Test;

import javax.security.auth.kerberos.KerberosPrincipal;
import javax.security.auth.kerberos.KerberosTicket;
import java.net.InetAddress;
import java.util.Date;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CredentialsProviderUtilTest {
    @Test
    public void testTicketNeedsRefreshYoungTicket() throws Exception {
        long   now      = System.currentTimeMillis();
        long   lifetime = 24 * 60 * 60 * 1000L;
        KerberosTicket ticket = ticket(now - lifetime / 10, lifetime); // 10% consumed

        assertFalse("a young ticket must not need a refresh",
                    CredentialsProviderUtil.ticketNeedsRefresh(ticket, now));
    }

    @Test
    public void testTicketNeedsRefreshPastRenewalWindow() throws Exception {
        long   now      = System.currentTimeMillis();
        long   lifetime = 24 * 60 * 60 * 1000L;
        KerberosTicket ticket = ticket(now - (long) (lifetime * 0.85), lifetime); // 85% consumed

        assertTrue("a ticket past 80% of its lifetime must refresh",
                   CredentialsProviderUtil.ticketNeedsRefresh(ticket, now));
    }

    @Test
    public void testTicketNeedsRefreshExpiredTicket() throws Exception {
        long   now      = System.currentTimeMillis();
        long   lifetime = 24 * 60 * 60 * 1000L;
        KerberosTicket ticket = ticket(now - 2 * lifetime, lifetime); // long expired

        assertTrue("an expired ticket must refresh",
                   CredentialsProviderUtil.ticketNeedsRefresh(ticket, now));
    }

    @Test
    public void testSpnegoRegistryDefaultsMatchZeroArgFactory() {
        AuthScheme scheme = CredentialsProviderUtil.createSpnegoAuthSchemeRegistry()
                              .lookup(AuthSchemes.SPNEGO).create(null);

        assertTrue("default registry must produce the plain SPNegoScheme (0-arg factory parity)",
                   scheme instanceof SPNegoScheme);
    }

    @Test
    public void testSpnegoRegistryExplicitSpnProducesConfiguredPrincipalScheme() {
        AuthScheme scheme = CredentialsProviderUtil.createSpnegoAuthSchemeRegistry(true, false, "HTTP@vip.corp")
                              .lookup(AuthSchemes.SPNEGO).create(null);

        assertTrue("an explicit SPN must switch the registry to the configured-principal scheme",
                   "ExplicitSpnSpnegoScheme".equals(scheme.getClass().getSimpleName()));
    }

    @Test
    public void testSpnegoNameTypeHostbasedForAtForm() throws Exception {
        assertEquals(GSSName.NT_HOSTBASED_SERVICE,
                     CredentialsProviderUtil.spnegoNameType("HTTP@os.host"));
    }

    @Test
    public void testSpnegoNameTypePrincipalForSlashForm() throws Exception {
        assertEquals(new Oid("1.2.840.113554.1.2.2.1"),
                     CredentialsProviderUtil.spnegoNameType("HTTP/os.host@REALM"));
    }

    @Test
    public void testTicketNeedsRefreshNullStartTimeFallsBackToAuthTime() throws Exception {
        long   now      = System.currentTimeMillis();
        long   lifetime = 24 * 60 * 60 * 1000L;
        KerberosTicket ticket = ticketWithNullStartTime(now - (long) (lifetime * 0.85), lifetime); // 85% consumed

        assertTrue("a ticket with a null start time must fall back to the auth time",
                   CredentialsProviderUtil.ticketNeedsRefresh(ticket, now));
    }

    @Test
    public void testTicketNeedsRefreshWithoutStartAndAuthTimeIsDue() throws Exception {
        KerberosTicket ticket = ticketWithoutStartAndAuthTime();

        assertTrue("a ticket with neither a start nor an auth time must be treated as due",
                   CredentialsProviderUtil.ticketNeedsRefresh(ticket, System.currentTimeMillis()));
    }

    private KerberosTicket ticketWithNullStartTime(long authTime, long lifetime) throws Exception {
        Date end       = new Date(authTime + lifetime);
        Date renewTill = new Date(authTime + lifetime);

        return new KerberosTicket(new byte[] {1}, new KerberosPrincipal("user@REALM"),
                                  new KerberosPrincipal("krbtgt/REALM@REALM"), new byte[] {2}, 0,
                                  new boolean[9], new Date(authTime), null, end, renewTill,
                                  new InetAddress[] {InetAddress.getLocalHost()});
    }

    private KerberosTicket ticketWithoutStartAndAuthTime() throws Exception {
        long   end       = System.currentTimeMillis() + 24 * 60 * 60 * 1000L;
        Date   endDate   = new Date(end);
        Date   renewTill = new Date(end);

        return new KerberosTicket(new byte[] {1}, new KerberosPrincipal("user@REALM"),
                                  new KerberosPrincipal("krbtgt/REALM@REALM"), new byte[] {2}, 0,
                                  new boolean[9], null, null, endDate, renewTill,
                                  new InetAddress[] {InetAddress.getLocalHost()});
    }

    private KerberosTicket ticket(long startTime, long lifetime) throws Exception {
        long   endTime    = startTime + lifetime;
        Date   authTime   = new Date(startTime);
        Date   start      = new Date(startTime);
        Date   end        = new Date(endTime);
        Date   renewTill  = new Date(endTime);

        return new KerberosTicket(new byte[] {1}, new KerberosPrincipal("user@REALM"),
                                  new KerberosPrincipal("krbtgt/REALM@REALM"), new byte[] {2}, 0,
                                  new boolean[9], authTime, start, end, renewTill,
                                  new InetAddress[] {InetAddress.getLocalHost()});
    }
}
