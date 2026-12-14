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

package org.apache.ranger.audit.utils;

import org.junit.Test;

import javax.net.ssl.SSLContext;

import java.util.Properties;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public class AuditSSLContextFactoryTest {
    private static final String RESOURCE_DIR = "src/test/resources/ssl";
    private static final String STORE_PASS   = "osstestpass";

    @Test
    public void testNoStoreConfiguredReturnsNull() {
        assertNull(AuditSSLContextFactory.getSSLContext(new Properties()));
    }

    @Test
    public void testKeystoreAndTruststoreBuildContext() {
        Properties props = new Properties();

        props.setProperty("xasecure.policymgr.clientssl.keystore", RESOURCE_DIR + "/test-keystore.p12");
        props.setProperty("xasecure.policymgr.clientssl.keystore.type", "pkcs12");
        props.setProperty("xasecure.policymgr.clientssl.keystore.password", STORE_PASS);
        props.setProperty("xasecure.policymgr.clientssl.truststore", RESOURCE_DIR + "/test-truststore.p12");
        props.setProperty("xasecure.policymgr.clientssl.truststore.type", "pkcs12");
        props.setProperty("xasecure.policymgr.clientssl.truststore.password", STORE_PASS);

        SSLContext sslContext = AuditSSLContextFactory.getSSLContext(props);

        assertNotNull(sslContext);
    }

    @Test
    public void testTruststoreOnlyBuildsContext() {
        Properties props = new Properties();

        props.setProperty("xasecure.policymgr.clientssl.truststore", RESOURCE_DIR + "/test-truststore.p12");
        props.setProperty("xasecure.policymgr.clientssl.truststore.type", "pkcs12");
        props.setProperty("xasecure.policymgr.clientssl.truststore.password", STORE_PASS);

        assertNotNull("a truststore-only setup is valid (server auth without client certs)",
                      AuditSSLContextFactory.getSSLContext(props));
    }

    @Test
    public void testWrongPasswordFailsAsConfigError() {
        Properties props = new Properties();

        props.setProperty("xasecure.policymgr.clientssl.keystore", RESOURCE_DIR + "/test-keystore.p12");
        props.setProperty("xasecure.policymgr.clientssl.keystore.type", "pkcs12");
        props.setProperty("xasecure.policymgr.clientssl.keystore.password", "wrong");
        props.setProperty("xasecure.policymgr.clientssl.truststore", RESOURCE_DIR + "/test-truststore.p12");
        props.setProperty("xasecure.policymgr.clientssl.truststore.type", "pkcs12");
        props.setProperty("xasecure.policymgr.clientssl.truststore.password", STORE_PASS);

        // a configured store that fails to load must NOT silently fall back to
        // the JVM trust: the caller defers/fails loudly instead
        org.junit.Assert.assertThrows(IllegalStateException.class,
                                      () -> AuditSSLContextFactory.getSSLContext(props));
    }

    @Test
    public void testCredentialReferenceWithoutStorePathFailsAsConfigError() {
        Properties props = new Properties();

        props.setProperty("xasecure.policymgr.clientssl.keystore.credential.file", "/some/jceks");

        org.junit.Assert.assertThrows(IllegalStateException.class,
                                      () -> AuditSSLContextFactory.getSSLContext(props));
    }

    @Test
    public void testKeystoreWithoutPasswordFailsAsConfigError() {
        Properties props = new Properties();

        props.setProperty("xasecure.policymgr.clientssl.keystore", RESOURCE_DIR + "/test-keystore.p12");
        props.setProperty("xasecure.policymgr.clientssl.keystore.type", "pkcs12");

        org.junit.Assert.assertThrows(IllegalStateException.class,
                                      () -> AuditSSLContextFactory.getSSLContext(props));
    }
}
