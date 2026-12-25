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

package org.apache.ranger.authorization.credutils.kerberos;

import org.apache.http.auth.AuthScope;
import org.apache.http.auth.Credentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.config.AuthSchemes;

/**
 * Holds the SPNEGO credential under a fixed any-host scope. The credential is a
 * single volatile field, so a refreshed credential is published atomically and
 * an http client holding this provider picks the new credential up on its next
 * auth challenge. An empty provider returns null from the lookup (the write
 * then fails with 401 instead of NPE).
 */
public class KerberosCredentialsProvider implements CredentialsProvider {
    private static final AuthScope SPNEGO_ANY = new AuthScope(AuthScope.ANY_HOST, AuthScope.ANY_PORT, AuthScope.ANY_REALM, AuthSchemes.SPNEGO);

    private volatile Credentials spnegoCredentials;

    @Override
    public void setCredentials(AuthScope authscope, Credentials credentials) {
        if (authscope == null || authscope.getScheme().regionMatches(true, 0, AuthSchemes.SPNEGO, 0, AuthSchemes.SPNEGO.length()) == false) {
            throw new IllegalArgumentException("Only " + AuthSchemes.SPNEGO + " auth scheme is supported in AuthScope");
        }

        this.spnegoCredentials = credentials;
    }

    @Override
    public Credentials getCredentials(AuthScope authscope) {
        Credentials current = spnegoCredentials;

        if (current == null || authscope == null || authscope.match(SPNEGO_ANY) < 0) {
            return null;
        }

        return current;
    }

    public void setSpnegoCredentials(Credentials credentials) {
        this.spnegoCredentials = credentials;
    }

    public boolean hasCredential() {
        return spnegoCredentials != null;
    }

    @Override
    public void clear() {
        this.spnegoCredentials = null;
    }

}
