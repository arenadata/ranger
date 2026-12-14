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
import org.apache.http.auth.AuthSchemeProvider;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.Credentials;
import org.apache.http.auth.KerberosCredentials;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.config.AuthSchemes;
import org.apache.hadoop.security.authentication.util.SubjectUtil;
import org.apache.http.config.Lookup;
import org.apache.http.config.RegistryBuilder;
import org.apache.http.impl.auth.SPNegoScheme;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.protocol.HttpContext;
import org.apache.ranger.authorization.credutils.kerberos.KerberosCredentialsProvider;
import org.apache.ranger.authorization.credutils.kerberos.KeytabJaasConf;
import org.ietf.jgss.GSSContext;
import org.ietf.jgss.GSSCredential;
import org.ietf.jgss.GSSException;
import org.ietf.jgss.GSSManager;
import org.ietf.jgss.GSSName;
import org.ietf.jgss.Oid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.security.auth.Subject;
import javax.security.auth.kerberos.KerberosPrincipal;
import javax.security.auth.kerberos.KerberosTicket;
import javax.security.auth.login.Configuration;
import javax.security.auth.login.LoginContext;
import java.math.BigDecimal;
import java.security.AccessController;
import java.security.PrivilegedActionException;
import java.security.PrivilegedExceptionAction;
import java.util.Collections;
import java.util.Date;
import java.util.Set;

public class CredentialsProviderUtil {
    private static final Logger logger = LoggerFactory.getLogger(CredentialsProviderUtil.class);
    private static final Oid SPNEGO_OID = getSpnegoOid();
    private static final Oid KRB5_PRINCIPAL_NAME_OID = getKrb5PrincipalNameOid();
    private static final String CRED_CONF_NAME = "ESClientLoginConf";
    public static long ticketExpireTime80 = 0;

    private static Oid getSpnegoOid() {
        Oid oid = null;
        try {
            oid = new Oid("1.3.6.1.5.5.2");
        } catch (GSSException gsse) {
            throw new RuntimeException(gsse);
        }
        return oid;
    }

    private static Oid getKrb5PrincipalNameOid() {
        Oid oid = null;
        try {
            oid = new Oid("1.2.840.113554.1.2.2.1");
        } catch (GSSException gsse) {
            throw new RuntimeException(gsse);
        }
        return oid;
    }

    /**
     * The SPNEGO auth-scheme registry with explicit control over the three
     * knobs the zero-argument {@code new SPNegoSchemeFactory()} hides. Defaults
     * {@code (true, true, null)} reproduce that factory byte-for-byte:
     * {@code stripPort=true} keeps the port out of the service principal,
     * {@code useCanonicalHostname=true} keeps the legacy reverse-DNS
     * canonicalization, {@code explicitSpn=null} builds {@code HTTP@host}.
     * Behind k8s Services / VIPs set {@code useCanonicalHostname=false} (and
     * optionally an explicit {@code HTTP/<host>[@REALM]} principal) so the SPN
     * is deterministic and independent of DNS reverse lookups.
     */
    public static Lookup<AuthSchemeProvider> createSpnegoAuthSchemeRegistry(final boolean stripPort,
                                                                            final boolean useCanonicalHostname,
                                                                            final String explicitSpn) {
        final String spn = explicitSpn == null ? null : explicitSpn.trim();

        return RegistryBuilder.<AuthSchemeProvider>create()
               .register(AuthSchemes.SPNEGO, new AuthSchemeProvider() {
                   @Override
                   public AuthScheme create(HttpContext context) {
                       return spn != null
                              ? new ExplicitSpnSpnegoScheme(stripPort, useCanonicalHostname, spn)
                              : new SPNegoScheme(stripPort, useCanonicalHostname);
                   }
               })
               .build();
    }

    /**
     * Byte-code parity with {@code new SPNegoSchemeFactory()} on httpclient
     * 4.5.13: stripPort=true, useCanonicalHostname=true, no explicit SPN.
     */
    public static Lookup<AuthSchemeProvider> createSpnegoAuthSchemeRegistry() {
        return createSpnegoAuthSchemeRegistry(true, true, null);
    }

    /**
     * The GSS name type for a configured explicit service principal:
     * {@code HTTP@<host>} imports as a host-based service (the realm is
     * resolved through domain_realm), {@code HTTP/<host>[@REALM]} imports as a
     * literal Kerberos principal.
     */
    static Oid spnegoNameType(String spn) throws GSSException {
        return spn.contains("/") ? KRB5_PRINCIPAL_NAME_OID : GSSName.NT_HOSTBASED_SERVICE;
    }

    /**
     * SPNegoScheme whose service principal is the configured one. The base
     * scheme always builds {@code HTTP@<host>} (possibly DNS-canonicalized)
     * and imports it as NT_HOSTBASED_SERVICE; this subclass imports the
     * configured principal directly, so the SPN is deterministic and
     * independent of reverse DNS.
     */
    private static final class ExplicitSpnSpnegoScheme extends SPNegoScheme {
        private final String explicitSpn;

        ExplicitSpnSpnegoScheme(boolean stripPort, boolean useCanonicalHostname, String explicitSpn) {
            super(stripPort, useCanonicalHostname);

            this.explicitSpn = explicitSpn;
        }

        @Override
        protected byte[] generateGSSToken(byte[] input, Oid oid, String authServer, Credentials credentials) throws GSSException {
            // ignore authServer: the configured principal is authoritative
            GSSManager   manager  = GSSManager.getInstance();
            GSSName      gssName  = manager.createName(explicitSpn, spnegoNameType(explicitSpn));
            GSSCredential gssCred = credentials instanceof KerberosCredentials
                                   ? ((KerberosCredentials) credentials).getGSSCredential()
                                   : null;
            GSSContext   context  = manager.createContext(gssName.canonicalize(oid), oid, gssCred, GSSContext.DEFAULT_LIFETIME);

            context.requestMutualAuth(true);

            return context.initSecContext(input == null ? new byte[0] : input, 0, input == null ? 0 : input.length);
        }
    }

    public static KerberosCredentialsProvider getKerberosCredentials(String user, String password){
        Subject subject;
        try {
            subject = login(user, password);
        } catch (PrivilegedActionException e) {
            logger.error("PrivilegedActionException:", e);
            throw new RuntimeException(e);
        }
        return buildProvider(subject, user);
    }

    public static KerberosCredentialsProvider buildProvider(Subject subject, String user) {
        KerberosCredentialsProvider credentialsProvider = new KerberosCredentialsProvider();

        installCredential(subject, user, credentialsProvider);

        return credentialsProvider;
    }

    public static void installCredential(Subject subject, String user, KerberosCredentialsProvider credentialsProvider) {
        credentialsProvider.setSpnegoCredentials(new KerberosCredentials(buildCredential(subject, user)));
    }

    private static GSSCredential buildCredential(Subject subject, String user) {
        final GSSManager gssManager = GSSManager.getInstance();
        try {
            final GSSName gssUserPrincipalName = gssManager.createName(user, GSSName.NT_USER_NAME);

            return doAsPrivilegedWrapper(subject,
                    (PrivilegedExceptionAction<GSSCredential>) () -> gssManager.createCredential(gssUserPrincipalName,
                            GSSCredential.DEFAULT_LIFETIME, SPNEGO_OID, GSSCredential.INITIATE_ONLY));
        } catch (GSSException | PrivilegedActionException e) {
            logger.error("Failed to build the Kerberos SPNEGO credential", e);
            throw new RuntimeException(e);
        }
    }

    /**
     * The TGT renewal window check without static state: the ticket is due for
     * refresh once 80% of its lifetime has passed. {@code getStartTime()} is
     * nullable per the KerberosTicket contract — fall back to the auth time,
     * and treat a ticket without any usable timestamps as due.
     */
    public static boolean ticketNeedsRefresh(KerberosTicket ticket, long now) {
        Date endTime   = ticket.getEndTime();
        Date startTime = ticket.getStartTime() != null ? ticket.getStartTime() : ticket.getAuthTime();

        if (endTime == null || startTime == null) {
            return true;
        }

        long lifetime = endTime.getTime() - startTime.getTime();
        long renewAt  = startTime.getTime() + (long) (lifetime * 0.8);

        return now >= renewAt;
    }

    /**
     * Whether the subject needs a (re-)login: it has no TGT yet, or the TGT is
     * past its renewal window.
     */
    public static boolean ticketDue(Subject subject, long now) {
        if (subject == null) {
            return true;
        }

        try {
            KerberosTicket tgt = getTGT(subject);

            return tgt == null || ticketNeedsRefresh(tgt, now);
        } catch (Throwable t) {
            // a destroyed or unreadable ticket cannot be trusted: treat it as due
            logger.debug("Kerberos ticket inspection failed: treating the ticket as due", t);

            return true;
        }
    }

    public static KerberosTicket getTGT(Subject subject) {
        Set<KerberosTicket> tickets = subject.getPrivateCredentials(KerberosTicket.class);
        for(KerberosTicket ticket: tickets) {
            KerberosPrincipal server = ticket.getServer();
            if (server.getName().equals("krbtgt/" + server.getRealm() + "@" + server.getRealm())) {
                if (logger.isDebugEnabled()) {
                    logger.debug("Client principal is \"" + ticket.getClient().getName() + "\".");
                    logger.debug("Server principal is \"" + ticket.getServer().getName() + "\".");
                }
                return ticket;
            }
        }
        return null;
    }

    public static Boolean ticketWillExpire(KerberosTicket ticket){
        long ticketExpireTime = ticket.getEndTime().getTime();
        long currrentTime = new Date().getTime();
        if (logger.isDebugEnabled()) {
            logger.debug("TicketExpireTime is:" + ticketExpireTime);
            logger.debug("currrentTime is:" + currrentTime);
        }
        if (ticketExpireTime80 == 0) {
            long timeDiff = ticketExpireTime - currrentTime;
            long timeDiff20 = Math.round(Float.parseFloat(BigDecimal.valueOf(timeDiff * 0.2).toPlainString()));
            ticketExpireTime80 = ticketExpireTime - timeDiff20;
        }
        if (logger.isDebugEnabled()) {
            logger.debug("ticketExpireTime80 is:" + ticketExpireTime80);
        }
        if (currrentTime > ticketExpireTime80) {
            if (logger.isDebugEnabled()) {
                logger.debug("Current time is more than 80% of Ticket Expire Time!!");
            }
            ticketExpireTime80 = 0;
            return true;
        }
        return false;
    }

    public static Subject login(String userPrincipalName, String keytabPath) throws PrivilegedActionException {
             Subject sub = AccessController.doPrivileged((PrivilegedExceptionAction<Subject>) () -> {
                final Subject subject = new Subject(false, Collections.singleton(new KerberosPrincipal(userPrincipalName)),
                        Collections.emptySet(), Collections.emptySet());
                Configuration conf = new KeytabJaasConf(userPrincipalName, keytabPath, false);

                LoginContext loginContext = new LoginContext(CRED_CONF_NAME, subject, null, conf);
                loginContext.login();
                return loginContext.getSubject();
            });
        return sub;
    }


    static <T> T doAsPrivilegedWrapper(final Subject subject, final PrivilegedExceptionAction<T> action)
            throws PrivilegedActionException {
        return SubjectUtil.doAs(subject, action);
    }

    public static CredentialsProvider getBasicCredentials(String user, String password) {
        CredentialsProvider credentialsProvider = new BasicCredentialsProvider();
        credentialsProvider.setCredentials(AuthScope.ANY,
                new UsernamePasswordCredentials(user, password));
        return credentialsProvider;
    }

}
