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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Pins the password resolution of the Admin TLS stores of {@link EmbeddedServer} (HTTPS connector,
 * key managers, trust managers) through the package-private static resolvers the private manager
 * methods call, including the interplay with the legacy ranger.credential.provider.path + alias
 * resolution; the resolver contract itself is pinned in agents-cred.
 */
public class EmbeddedServerCredentialPairTest {

    private static final String CONNECTOR_PASS_PROPERTY             = "ranger.service.https.attrib.keystore.pass";
    private static final String CONNECTOR_CREDENTIAL_FILE_PROPERTY  = CONNECTOR_PASS_PROPERTY + ".credential.file";
    private static final String CONNECTOR_ALIAS_PROPERTY            = CONNECTOR_PASS_PROPERTY + ".alias";
    private static final String CONNECTOR_LEGACY_ALIAS_PROPERTY     = "ranger.service.https.attrib.keystore.credential.alias";
    private static final String PROVIDER_PATH_PROPERTY              = "ranger.credential.provider.path";
    private static final String KEYSTORE_PASSWORD_PROPERTY          = "ranger.keystore.password";
    private static final String KEYSTORE_CREDENTIAL_FILE_PROPERTY   = KEYSTORE_PASSWORD_PROPERTY + ".credential.file";
    private static final String KEYSTORE_ALIAS_PROPERTY             = KEYSTORE_PASSWORD_PROPERTY + ".alias";
    private static final String KEYSTORE_LEGACY_ALIAS_PROPERTY      = "ranger.keystore.alias";
    private static final String TRUSTSTORE_PASSWORD_PROPERTY        = "ranger.truststore.password";
    private static final String TRUSTSTORE_CREDENTIAL_FILE_PROPERTY = TRUSTSTORE_PASSWORD_PROPERTY + ".credential.file";
    private static final String TRUSTSTORE_ALIAS_PROPERTY           = TRUSTSTORE_PASSWORD_PROPERTY + ".alias";
    private static final String TRUSTSTORE_LEGACY_ALIAS_PROPERTY    = "ranger.truststore.alias";
    private static final String KEYSTORE_FILE_TYPE_PROPERTY         = "ranger.keystore.file.type";
    private static final String TRUSTSTORE_FILE_TYPE_PROPERTY       = "ranger.truststore.file.type";

    /** Every configuration key any test of this class touches; snapshot-protected and purged around each test. */
    private static final String[] CONFIG_KEYS_TOUCHED = {
            CONNECTOR_PASS_PROPERTY,
            CONNECTOR_CREDENTIAL_FILE_PROPERTY, CONNECTOR_ALIAS_PROPERTY, CONNECTOR_LEGACY_ALIAS_PROPERTY,
            PROVIDER_PATH_PROPERTY,
            KEYSTORE_PASSWORD_PROPERTY, KEYSTORE_CREDENTIAL_FILE_PROPERTY, KEYSTORE_ALIAS_PROPERTY, KEYSTORE_LEGACY_ALIAS_PROPERTY,
            TRUSTSTORE_PASSWORD_PROPERTY, TRUSTSTORE_CREDENTIAL_FILE_PROPERTY, TRUSTSTORE_ALIAS_PROPERTY, TRUSTSTORE_LEGACY_ALIAS_PROPERTY,
            KEYSTORE_FILE_TYPE_PROPERTY, TRUSTSTORE_FILE_TYPE_PROPERTY
    };

    private static final String CONNECTOR_ALIAS         = "tls.connector.keystore.pass";
    private static final String KEYSTORE_ALIAS          = "tls.keystore.password";
    private static final String TRUSTSTORE_ALIAS        = "tls.truststore.password";
    private static final String MISSING_ALIAS           = "no.such.tls.alias";
    private static final String LEGACY_CONNECTOR_ALIAS  = "legacy.connector.keystore.pass";
    private static final String LEGACY_KEYSTORE_ALIAS   = "legacy.keystore.password";
    private static final String LEGACY_TRUSTSTORE_ALIAS = "legacy.truststore.password";
    private static final String RAW_PASSWORD            = "raw-tls-secret";
    private static final String STORED_PASSWORD         = "stored-tls-secret";
    private static final String LEGACY_PASSWORD         = "legacy-tls-secret";
    private static final String KEYSTORE_FILE_TYPE      = "jceks";

    @ClassRule
    public static final TemporaryFolder TEMP_FOLDER = new TemporaryFolder();

    private static String pairStoreUrl;
    private static String legacyStoreUrl;

    /** Snapshot of the configuration keys this class touches, taken before each test purges them. */
    private Map<String, String> originalConfig;

    @BeforeClass
    public static void setUpClass() throws Exception {
        pairStoreUrl = "localjceks://file/" + TEMP_FOLDER.newFile("ranger-embedded-server-test-pair.jceks").getAbsolutePath();
        createCredentialEntry(pairStoreUrl, CONNECTOR_ALIAS, STORED_PASSWORD);
        createCredentialEntry(pairStoreUrl, KEYSTORE_ALIAS, STORED_PASSWORD);
        createCredentialEntry(pairStoreUrl, TRUSTSTORE_ALIAS, STORED_PASSWORD);

        legacyStoreUrl = "localjceks://file/" + TEMP_FOLDER.newFile("ranger-embedded-server-test-legacy.jceks").getAbsolutePath();
        createCredentialEntry(legacyStoreUrl, LEGACY_CONNECTOR_ALIAS, LEGACY_PASSWORD);
        createCredentialEntry(legacyStoreUrl, LEGACY_KEYSTORE_ALIAS, LEGACY_PASSWORD);
        createCredentialEntry(legacyStoreUrl, LEGACY_TRUSTSTORE_ALIAS, LEGACY_PASSWORD);
    }

    @Before
    public void setUp() {
        Properties config = EmbeddedServerUtil.getRangerConfigProperties();

        originalConfig = new HashMap<>();
        for (String key : CONFIG_KEYS_TOUCHED) {
            String value = config.getProperty(key);
            if (value != null) {
                originalConfig.put(key, value);
            }
            config.remove(key);
        }

        setConfig(KEYSTORE_FILE_TYPE_PROPERTY, KEYSTORE_FILE_TYPE);
        setConfig(CONNECTOR_PASS_PROPERTY, RAW_PASSWORD);
    }

    @After
    public void tearDown() {
        Properties config = EmbeddedServerUtil.getRangerConfigProperties();
        for (String key : CONFIG_KEYS_TOUCHED) {
            config.remove(key);
        }
        config.putAll(originalConfig);
    }

    @Test
    public void pairPresentResolvesStoredPasswordAtAllThreeSites() {
        setConfig(CONNECTOR_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        setConfig(CONNECTOR_ALIAS_PROPERTY, CONNECTOR_ALIAS);
        setConfig(KEYSTORE_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        setConfig(KEYSTORE_ALIAS_PROPERTY, KEYSTORE_ALIAS);
        setConfig(TRUSTSTORE_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        setConfig(TRUSTSTORE_ALIAS_PROPERTY, TRUSTSTORE_ALIAS);

        assertEquals("the connector keystore password must be resolved from the credential store", STORED_PASSWORD, resolveConnector());
        assertEquals("the keystore password of the key managers must be resolved from the credential store", STORED_PASSWORD, resolveKeyStore());
        assertEquals("the truststore password of the trust managers must be resolved from the credential store", STORED_PASSWORD, resolveTrustStore());
    }

    @Test
    public void noPairKeepsLegacyAliasResolutionAtAllThreeSites() {
        setConfig(PROVIDER_PATH_PROPERTY, legacyStoreUrl);
        setConfig(CONNECTOR_LEGACY_ALIAS_PROPERTY, LEGACY_CONNECTOR_ALIAS);
        setConfig(KEYSTORE_LEGACY_ALIAS_PROPERTY, LEGACY_KEYSTORE_ALIAS);
        setConfig(TRUSTSTORE_LEGACY_ALIAS_PROPERTY, LEGACY_TRUSTSTORE_ALIAS);

        assertEquals("without the pair the connector must use the legacy credential alias path", LEGACY_PASSWORD, resolveConnector());
        assertEquals("without the pair the key managers must use the legacy credential alias path", LEGACY_PASSWORD, resolveKeyStore());
        assertEquals("without the pair the trust managers must use the legacy credential alias path", LEGACY_PASSWORD, resolveTrustStore());
    }

    @Test
    public void noPairAndNoLegacyPathKeepsPreviousNullValues() {
        assertNull("without pair and legacy path the connector keystore password must stay null as before", resolveConnector());
        assertNull("without pair and legacy path the keystore password of the key managers must stay null as before", resolveKeyStore());
        assertNull("without pair and legacy path the truststore password of the trust managers must stay null as before", resolveTrustStore());
    }

    @Test
    public void fullPairWinsOverWorkingLegacyAliasAtAllThreeSites() {
        setConfig(PROVIDER_PATH_PROPERTY, legacyStoreUrl);
        setConfig(CONNECTOR_LEGACY_ALIAS_PROPERTY, LEGACY_CONNECTOR_ALIAS);
        setConfig(KEYSTORE_LEGACY_ALIAS_PROPERTY, LEGACY_KEYSTORE_ALIAS);
        setConfig(TRUSTSTORE_LEGACY_ALIAS_PROPERTY, LEGACY_TRUSTSTORE_ALIAS);
        setConfig(CONNECTOR_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        setConfig(CONNECTOR_ALIAS_PROPERTY, CONNECTOR_ALIAS);
        setConfig(KEYSTORE_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        setConfig(KEYSTORE_ALIAS_PROPERTY, KEYSTORE_ALIAS);
        setConfig(TRUSTSTORE_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        setConfig(TRUSTSTORE_ALIAS_PROPERTY, TRUSTSTORE_ALIAS);

        assertEquals("a full pair must win over a working legacy alias at the connector", STORED_PASSWORD, resolveConnector());
        assertEquals("a full pair must win over a working legacy alias at the key managers", STORED_PASSWORD, resolveKeyStore());
        assertEquals("a full pair must win over a working legacy alias at the trust managers", STORED_PASSWORD, resolveTrustStore());
    }

    @Test
    public void halfPairAndStoreMissKeepWorkingLegacyAliasValue() {
        setConfig(PROVIDER_PATH_PROPERTY, legacyStoreUrl);
        setConfig(CONNECTOR_LEGACY_ALIAS_PROPERTY, LEGACY_CONNECTOR_ALIAS);
        setConfig(KEYSTORE_LEGACY_ALIAS_PROPERTY, LEGACY_KEYSTORE_ALIAS);
        setConfig(TRUSTSTORE_LEGACY_ALIAS_PROPERTY, LEGACY_TRUSTSTORE_ALIAS);
        setConfig(CONNECTOR_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        setConfig(KEYSTORE_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        setConfig(TRUSTSTORE_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);

        assertEquals("a half pair must fall back to the working legacy alias value at the connector", LEGACY_PASSWORD, resolveConnector());
        assertEquals("a half pair must fall back to the working legacy alias value at the key managers", LEGACY_PASSWORD, resolveKeyStore());
        assertEquals("a half pair must fall back to the working legacy alias value at the trust managers", LEGACY_PASSWORD, resolveTrustStore());

        setConfig(CONNECTOR_ALIAS_PROPERTY, MISSING_ALIAS);
        setConfig(KEYSTORE_ALIAS_PROPERTY, MISSING_ALIAS);
        setConfig(TRUSTSTORE_ALIAS_PROPERTY, MISSING_ALIAS);

        assertEquals("a missing credential must fall back to the working legacy alias value at the connector", LEGACY_PASSWORD, resolveConnector());
        assertEquals("a missing credential must fall back to the working legacy alias value at the key managers", LEGACY_PASSWORD, resolveKeyStore());
        assertEquals("a missing credential must fall back to the working legacy alias value at the trust managers", LEGACY_PASSWORD, resolveTrustStore());
    }

    @Test
    public void storeMissOverYieldingLegacyPathFallsBackToClearTextOnlyAtConnector() {
        setConfig(PROVIDER_PATH_PROPERTY, legacyStoreUrl);
        setConfig(CONNECTOR_LEGACY_ALIAS_PROPERTY, MISSING_ALIAS);
        setConfig(KEYSTORE_LEGACY_ALIAS_PROPERTY, MISSING_ALIAS);
        setConfig(TRUSTSTORE_LEGACY_ALIAS_PROPERTY, MISSING_ALIAS);
        setConfig(CONNECTOR_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        setConfig(CONNECTOR_ALIAS_PROPERTY, MISSING_ALIAS);
        setConfig(KEYSTORE_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        setConfig(KEYSTORE_ALIAS_PROPERTY, MISSING_ALIAS);
        setConfig(TRUSTSTORE_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        setConfig(TRUSTSTORE_ALIAS_PROPERTY, MISSING_ALIAS);

        assertEquals("after a legacy read that yields nothing the connector must fall back to the clear-text keystore.pass property", RAW_PASSWORD, resolveConnector());
        assertNull("the key managers have no clear-text fallback, a store miss over a yielding legacy path stays null", resolveKeyStore());
        assertNull("the trust managers have no clear-text fallback, a store miss over a yielding legacy path stays null", resolveTrustStore());
    }

    @Test
    public void halfPairWithoutLegacyPathKeepsPreviousNullValues() {
        setConfig(CONNECTOR_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        setConfig(KEYSTORE_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        setConfig(TRUSTSTORE_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);

        assertNull("a half pair without a legacy path must keep the previous null behaviour at the connector, not the clear-text property", resolveConnector());
        assertNull("a half pair without a legacy path must keep the previous null behaviour at the key managers", resolveKeyStore());
        assertNull("a half pair without a legacy path must keep the previous null behaviour at the trust managers", resolveTrustStore());
    }

    @Test
    public void unresolvablePairWarnsExactlyOnceWithoutSecrets() {
        setConfig(CONNECTOR_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);

        List<String> warnings   = new ArrayList<>();
        WarningCapture capture = new WarningCapture(warnings);

        try {
            assertNull("a half pair without a legacy path must keep the previous null behaviour", resolveConnector());

            assertEquals("expected exactly one warning, got: " + warnings, 1, warnings.size());
            assertFalse("the warning must not contain the raw password: " + warnings.get(0), warnings.get(0).contains(RAW_PASSWORD));
            assertFalse("the warning must not contain the stored password: " + warnings.get(0), warnings.get(0).contains(STORED_PASSWORD));
        } finally {
            capture.close();
        }
    }

    @Test
    public void noPairResolutionDoesNotConsultAnotherSitesPair() {
        // half pairs of the keystore and truststore sites must not produce warnings while the
        // connector resolution runs without its own pair
        setConfig(KEYSTORE_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        setConfig(TRUSTSTORE_ALIAS_PROPERTY, TRUSTSTORE_ALIAS);
        setConfig(PROVIDER_PATH_PROPERTY, legacyStoreUrl);
        setConfig(CONNECTOR_LEGACY_ALIAS_PROPERTY, LEGACY_CONNECTOR_ALIAS);

        List<String> warnings   = new ArrayList<>();
        WarningCapture capture = new WarningCapture(warnings);

        try {
            assertEquals("without its own pair the connector must use the legacy credential alias path", LEGACY_PASSWORD, resolveConnector());
            assertTrue("no warning is expected when no pair of the resolved site is configured, got: " + warnings, warnings.isEmpty());
        } finally {
            capture.close();
        }
    }

    /** Attaches a WARN-level {@link ListAppender} to the EmbeddedServer logger; {@link #close()} restores the logger. */
    private final class WarningCapture {
        private final Logger                      logger;
        private final Level                       originalLevel;
        private final ListAppender<ILoggingEvent> appender;

        private WarningCapture(List<String> warnings) {
            logger        = (Logger) LoggerFactory.getLogger(EmbeddedServer.class);
            originalLevel = logger.getLevel();

            appender = new ListAppender<ILoggingEvent>() {
                @Override
                protected void append(ILoggingEvent event) {
                    super.append(event);
                    if (Level.WARN.equals(event.getLevel())) {
                        warnings.add(event.getFormattedMessage());
                    }
                }
            };

            appender.setContext(logger.getLoggerContext());
            appender.start();
            logger.addAppender(appender);
            logger.setLevel(Level.WARN);
        }

        private void close() {
            logger.detachAppender(appender);
            appender.stop();
            logger.setLevel(originalLevel);
        }
    }

    private String resolveConnector() {
        return EmbeddedServer.resolveConnectorKeystorePassword(
                EmbeddedServerUtil.getConfig(CONNECTOR_PASS_PROPERTY),
                EmbeddedServerUtil.getConfig(CONNECTOR_CREDENTIAL_FILE_PROPERTY),
                EmbeddedServerUtil.getConfig(CONNECTOR_ALIAS_PROPERTY),
                EmbeddedServerUtil.getConfig(PROVIDER_PATH_PROPERTY),
                EmbeddedServerUtil.getConfig(CONNECTOR_LEGACY_ALIAS_PROPERTY, "keyStoreCredentialAlias"),
                EmbeddedServerUtil.getConfig(KEYSTORE_FILE_TYPE_PROPERTY, KEYSTORE_FILE_TYPE));
    }

    private String resolveKeyStore() {
        return EmbeddedServer.resolveKeyStorePassword(
                EmbeddedServerUtil.getConfig(KEYSTORE_CREDENTIAL_FILE_PROPERTY),
                EmbeddedServerUtil.getConfig(KEYSTORE_ALIAS_PROPERTY),
                EmbeddedServerUtil.getConfig(KEYSTORE_LEGACY_ALIAS_PROPERTY),
                EmbeddedServerUtil.getConfig(PROVIDER_PATH_PROPERTY),
                EmbeddedServerUtil.getConfig(KEYSTORE_FILE_TYPE_PROPERTY, KEYSTORE_FILE_TYPE));
    }

    private String resolveTrustStore() {
        return EmbeddedServer.resolveTrustStorePassword(
                EmbeddedServerUtil.getConfig(TRUSTSTORE_CREDENTIAL_FILE_PROPERTY),
                EmbeddedServerUtil.getConfig(TRUSTSTORE_ALIAS_PROPERTY),
                EmbeddedServerUtil.getConfig(TRUSTSTORE_LEGACY_ALIAS_PROPERTY),
                EmbeddedServerUtil.getConfig(PROVIDER_PATH_PROPERTY),
                EmbeddedServerUtil.getConfig(TRUSTSTORE_FILE_TYPE_PROPERTY, KEYSTORE_FILE_TYPE));
    }

    private void setConfig(String key, String value) {
        EmbeddedServerUtil.getRangerConfigProperties().setProperty(key, value);
    }

    private static void createCredentialEntry(String url, String alias, String value) throws Exception {
        Configuration hadoopConf = new Configuration();
        hadoopConf.set(CredentialProviderFactory.CREDENTIAL_PROVIDER_PATH, url);

        CredentialProvider provider = CredentialProviderFactory.getProviders(hadoopConf).get(0);
        provider.createCredentialEntry(alias, value.toCharArray());
        provider.flush();
    }

}
