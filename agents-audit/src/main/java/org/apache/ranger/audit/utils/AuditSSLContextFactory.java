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

import org.apache.commons.lang3.StringUtils;
import org.apache.ranger.audit.provider.BaseAuditHandler;
import org.apache.ranger.audit.provider.MiscUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.KeyManagementException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.UnrecoverableKeyException;
import java.security.cert.CertificateException;
import java.util.Properties;
import java.util.function.Function;

/**
 * Builds an SSLContext from the standard ranger clientssl properties
 * (xasecure.policymgr.clientssl.*): the same keys and the same credential
 * provider mechanism the solr audit destination uses, so the platform renders
 * them once and both destinations work. Returns null when neither a keystore
 * nor a truststore is configured — callers then keep the JVM default context.
 */
public final class AuditSSLContextFactory {
    private static final Logger LOG = LoggerFactory.getLogger(AuditSSLContextFactory.class);

    private static final String SSL_CONTEXT_ALGO     = "TLS";
    private static final String KEYMANAGER_ALGO      = KeyManagerFactory.getDefaultAlgorithm();
    private static final String TRUSTMANAGER_ALGO    = TrustManagerFactory.getDefaultAlgorithm();
    private static final String KEYSTORE_TYPE_DEFAULT = BaseAuditHandler.RANGER_POLICYMGR_CLIENT_KEY_FILE_TYPE_DEFAULT;
    private static final String TRUSTSTORE_TYPE_DEFAULT = BaseAuditHandler.RANGER_POLICYMGR_TRUSTSTORE_FILE_TYPE_DEFAULT;

    private AuditSSLContextFactory() {
    }

    public static SSLContext getSSLContext(Properties props) {
        return getSSLContext(key -> MiscUtil.getStringProperty(props, key));
    }

    /**
     * Returns null ONLY when no clientssl store is configured at all (plain
     * JVM default context). A configured store that cannot be loaded throws
     * IllegalStateException — callers must not fall back to the JVM default
     * for a misconfigured TLS setup.
     */
    public static SSLContext getSSLContext(Function<String, String> propertyResolver) {
        KeyManager[]   keyManagers   = getKeyManagers(propertyResolver);
        TrustManager[] trustManagers = getTrustManagers(propertyResolver);

        if (keyManagers == null && trustManagers == null) {
            return null;
        }

        try {
            SSLContext sslContext = SSLContext.getInstance(SSL_CONTEXT_ALGO);

            sslContext.init(keyManagers, trustManagers, new SecureRandom());

            return sslContext;
        } catch (NoSuchAlgorithmException | KeyManagementException e) {
            LOG.error("Failed to initialize the SSL context", e);

            throw new IllegalStateException("Failed to initialize the audit SSL context", e);
        }
    }

    private static KeyManager[] getKeyManagers(Function<String, String> resolver) {
        String credentialProviderPath = resolver.apply(BaseAuditHandler.RANGER_POLICYMGR_CLIENT_KEY_FILE_CREDENTIAL);
        String keyStoreAlias          = BaseAuditHandler.RANGER_POLICYMGR_CLIENT_KEY_FILE_CREDENTIAL_ALIAS;
        String keyStoreFile           = resolver.apply(BaseAuditHandler.RANGER_POLICYMGR_CLIENT_KEY_FILE);
        String keyStoreFilepwd        = resolver.apply(BaseAuditHandler.RANGER_POLICYMGR_CLIENT_KEY_FILE_PASSWORD);

        // "configured" is decided from the raw inputs BEFORE the alias lookup:
        // an unresolved credential reference must not silently disable TLS.
        // Blank counts as unset: a template may render whitespace-only values.
        if (StringUtils.isBlank(keyStoreFile) && StringUtils.isBlank(keyStoreFilepwd) && StringUtils.isBlank(credentialProviderPath)) {
            return null;
        }

        if (StringUtils.isNotBlank(credentialProviderPath)) {
            if (StringUtils.isBlank(keyStoreFile)) {
                throw new IllegalStateException("xasecure.policymgr.clientssl.keystore.credential.file is set but the keystore path is missing");
            }

            keyStoreFilepwd = MiscUtil.getCredentialString(credentialProviderPath, keyStoreAlias);

            if (StringUtils.isBlank(keyStoreFilepwd)) {
                throw new IllegalStateException("keystore credential alias [" + keyStoreAlias + "] did not resolve in the credential provider");
            }
        } else if (StringUtils.isBlank(keyStoreFile) || StringUtils.isBlank(keyStoreFilepwd)) {
            throw new IllegalStateException("xasecure.policymgr.clientssl.keystore is configured incompletely: both the keystore file and its password are required");
        }

        try (InputStream in = new FileInputStream(keyStoreFile)) {
            String keyStoreType = resolver.apply(BaseAuditHandler.RANGER_POLICYMGR_CLIENT_KEY_FILE_TYPE);
            keyStoreType = StringUtils.isNotBlank(keyStoreType) ? keyStoreType : KEYSTORE_TYPE_DEFAULT;

            KeyStore keyStore = KeyStore.getInstance(keyStoreType);

            keyStore.load(in, keyStoreFilepwd.toCharArray());

            KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance(KEYMANAGER_ALGO);

            keyManagerFactory.init(keyStore, keyStoreFilepwd.toCharArray());

            return keyManagerFactory.getKeyManagers();
        } catch (KeyStoreException | NoSuchAlgorithmException | CertificateException | IOException |
                 UnrecoverableKeyException e) {
            throw new IllegalStateException("Failed to load the configured audit keystore [" + keyStoreFile + "]", e);
        }
    }

    private static TrustManager[] getTrustManagers(Function<String, String> resolver) {
        String credentialProviderPath = resolver.apply(BaseAuditHandler.RANGER_POLICYMGR_TRUSTSTORE_FILE_CREDENTIAL);
        String trustStoreAlias        = BaseAuditHandler.RANGER_POLICYMGR_TRUSTSTORE_FILE_CREDENTIAL_ALIAS;
        String trustStoreFile         = resolver.apply(BaseAuditHandler.RANGER_POLICYMGR_TRUSTSTORE_FILE);
        String trustStoreFilepwd      = resolver.apply(BaseAuditHandler.RANGER_POLICYMGR_TRUSTSTORE_FILE_PASSWORD);

        if (StringUtils.isBlank(trustStoreFile) && StringUtils.isBlank(trustStoreFilepwd) && StringUtils.isBlank(credentialProviderPath)) {
            return null;
        }

        if (StringUtils.isNotBlank(credentialProviderPath)) {
            if (StringUtils.isBlank(trustStoreFile)) {
                throw new IllegalStateException("xasecure.policymgr.clientssl.truststore.credential.file is set but the truststore path is missing");
            }

            trustStoreFilepwd = MiscUtil.getCredentialString(credentialProviderPath, trustStoreAlias);

            if (StringUtils.isBlank(trustStoreFilepwd)) {
                throw new IllegalStateException("truststore credential alias [" + trustStoreAlias + "] did not resolve in the credential provider");
            }
        } else if (StringUtils.isBlank(trustStoreFile) || StringUtils.isBlank(trustStoreFilepwd)) {
            throw new IllegalStateException("xasecure.policymgr.clientssl.truststore is configured incompletely: both the truststore file and its password are required");
        }

        try (InputStream in = new FileInputStream(trustStoreFile)) {
            String trustStoreType = resolver.apply(BaseAuditHandler.RANGER_POLICYMGR_TRUSTSTORE_FILE_TYPE);
            trustStoreType = StringUtils.isNotBlank(trustStoreType) ? trustStoreType : TRUSTSTORE_TYPE_DEFAULT;

            KeyStore trustStore = KeyStore.getInstance(trustStoreType);

            trustStore.load(in, trustStoreFilepwd.toCharArray());

            TrustManagerFactory trustManagerFactory = TrustManagerFactory.getInstance(TRUSTMANAGER_ALGO);

            trustManagerFactory.init(trustStore);

            return trustManagerFactory.getTrustManagers();
        } catch (KeyStoreException | NoSuchAlgorithmException | CertificateException | IOException e) {
            throw new IllegalStateException("Failed to load the configured audit truststore [" + trustStoreFile + "]", e);
        }
    }
}
