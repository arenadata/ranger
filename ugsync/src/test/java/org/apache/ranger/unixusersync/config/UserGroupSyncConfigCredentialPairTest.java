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

package org.apache.ranger.unixusersync.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Verifies how the four password getters of {@link UserGroupSyncConfig} resolve the optional
 * password.credential.file / password.alias pairs before the legacy credstore alias path runs;
 * the shared resolver contract is pinned in agents-cred. Each test builds its own Properties
 * and drives its own config instance through the package-private constructor, so the global
 * singleton of {@link UserGroupSyncConfig#getInstance()} is not touched.
 */
public class UserGroupSyncConfigCredentialPairTest {

    private static final String KEYSTORE_PASSWORD_PROPERTY   = "ranger.usersync.keystore.password";
    private static final String TRUSTSTORE_PASSWORD_PROPERTY = "ranger.usersync.truststore.password";
    private static final String LDAP_BIND_PASSWORD_PROPERTY  = "ranger.usersync.ldap.ldapbindpassword";
    private static final String POLICY_MGR_PASSWORD_PROPERTY = "ranger.usersync.policymgr.password";

    private static final String CREDENTIAL_FILE_SUFFIX = ".credential.file";
    private static final String ALIAS_SUFFIX           = ".alias";

    private static final String LEGACY_CREDSTORE_PROPERTY    = "ranger.usersync.credstore.filename";
    private static final String POLICY_MGR_KEYSTORE_PROPERTY = "ranger.usersync.policymgr.keystore";
    private static final String POLICY_MGR_ALIAS_PROPERTY    = "ranger.usersync.policymgr.alias";

    private static final String PAIR_ALIAS    = "Usersync.Pair.Password"; // mixed case on purpose
    private static final String MISSING_ALIAS = "no.such.ugsync.alias";

    // the legacy aliases the getters resolve against the legacy credstore; CredentialReader lower-cases them
    private static final String LEGACY_SSL_KEY_ALIAS    = "usersync.ssl.key.password";
    private static final String LEGACY_SSL_TRUST_ALIAS  = "usersync.ssl.truststore.password";
    private static final String LEGACY_LDAP_BIND_ALIAS  = "ranger.usersync.ldap.bindalias";
    private static final String LEGACY_POLICY_MGR_ALIAS = "policymgr.user.password";

    private static final String RAW_PASSWORD    = "raw-ugsync-secret";
    private static final String STORED_PASSWORD = "stored-ugsync-secret";
    private static final String LEGACY_PASSWORD = "legacy-ugsync-secret";

    @TempDir
    static Path tempDir;

    private static String pairStoreUrl;
    private static String legacyStoreUrl;

    /** Formatted messages of the WARN events recorded for the UserGroupSyncConfig logger; cleared before each test. */
    private final List<String> warnings = new ArrayList<>();

    private Logger                      configLogger;
    private Level                       originalLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeAll
    static void createCredentialStores() throws Exception {
        pairStoreUrl = "localjceks://file/" + tempDir.resolve("ranger-ugsync-pair-store.jceks").toAbsolutePath();
        createCredentialEntry(pairStoreUrl, PAIR_ALIAS, STORED_PASSWORD);

        legacyStoreUrl = "localjceks://file/" + tempDir.resolve("ranger-ugsync-legacy-store.jceks").toAbsolutePath();
        createCredentialEntry(legacyStoreUrl, LEGACY_SSL_KEY_ALIAS, LEGACY_PASSWORD);
        createCredentialEntry(legacyStoreUrl, LEGACY_SSL_TRUST_ALIAS, LEGACY_PASSWORD);
        createCredentialEntry(legacyStoreUrl, LEGACY_LDAP_BIND_ALIAS, LEGACY_PASSWORD);
        createCredentialEntry(legacyStoreUrl, LEGACY_POLICY_MGR_ALIAS, LEGACY_PASSWORD);
    }

    @BeforeEach
    void setUp() {
        warnings.clear();

        configLogger  = (Logger) LoggerFactory.getLogger(UserGroupSyncConfig.class);
        originalLevel = configLogger.getLevel();

        appender = new ListAppender<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                super.append(event);
                if (Level.WARN.equals(event.getLevel())) {
                    warnings.add(event.getFormattedMessage());
                }
            }
        };

        appender.setContext(configLogger.getLoggerContext());
        appender.start();

        configLogger.addAppender(appender);
        configLogger.setLevel(Level.WARN);
    }

    @AfterEach
    void tearDown() {
        try {
            configLogger.detachAppender(appender);
        } finally {
            appender.stop();
            configLogger.setLevel(originalLevel);
        }
    }

    @Test
    void noPairKeepsLegacyBehaviourForAllFourGetters() {
        // without the legacy credstore the raw password property is returned as is
        assertEquals(RAW_PASSWORD, new UserGroupSyncConfig(propertiesWithRaw(KEYSTORE_PASSWORD_PROPERTY)).getSSLKeyStorePathPassword());
        assertEquals(RAW_PASSWORD, new UserGroupSyncConfig(propertiesWithRaw(TRUSTSTORE_PASSWORD_PROPERTY)).getSSLTrustStorePathPassword());
        assertEquals(RAW_PASSWORD, new UserGroupSyncConfig(propertiesWithRaw(LDAP_BIND_PASSWORD_PROPERTY)).getLdapBindPassword());

        Properties policyMgr = propertiesWithRaw(POLICY_MGR_PASSWORD_PROPERTY);
        policyMgr.setProperty(POLICY_MGR_KEYSTORE_PROPERTY, legacyStoreUrl);
        assertEquals(RAW_PASSWORD, new UserGroupSyncConfig(policyMgr).getPolicyMgrPassword());

        // with the legacy credstore configured the legacy alias path result is returned unchanged
        assertEquals(LEGACY_PASSWORD, new UserGroupSyncConfig(withLegacyCredstore(propertiesWithRaw(KEYSTORE_PASSWORD_PROPERTY))).getSSLKeyStorePathPassword());
        assertEquals(LEGACY_PASSWORD, new UserGroupSyncConfig(withLegacyCredstore(propertiesWithRaw(TRUSTSTORE_PASSWORD_PROPERTY))).getSSLTrustStorePathPassword());
        assertEquals(LEGACY_PASSWORD, new UserGroupSyncConfig(withLegacyCredstore(propertiesWithRaw(LDAP_BIND_PASSWORD_PROPERTY))).getLdapBindPassword());

        Properties legacyPolicyMgr = new Properties();
        legacyPolicyMgr.setProperty(POLICY_MGR_KEYSTORE_PROPERTY, legacyStoreUrl);
        legacyPolicyMgr.setProperty(POLICY_MGR_ALIAS_PROPERTY, LEGACY_POLICY_MGR_ALIAS);
        assertEquals(LEGACY_PASSWORD, new UserGroupSyncConfig(legacyPolicyMgr).getPolicyMgrPassword());

        assertTrue(warnings.isEmpty(), "no warning is expected when no pair is set, got: " + warnings);
    }

    @Test
    void fullPairYieldsStoredValueForAllFourGettersWithoutWritingTheProperty() {
        Properties keyStore = withPair(KEYSTORE_PASSWORD_PROPERTY, propertiesWithRaw(KEYSTORE_PASSWORD_PROPERTY));
        assertEquals(STORED_PASSWORD, new UserGroupSyncConfig(keyStore).getSSLKeyStorePathPassword());

        Properties trustStore = withPair(TRUSTSTORE_PASSWORD_PROPERTY, propertiesWithRaw(TRUSTSTORE_PASSWORD_PROPERTY));
        assertEquals(STORED_PASSWORD, new UserGroupSyncConfig(trustStore).getSSLTrustStorePathPassword());

        Properties ldapBind = withPair(LDAP_BIND_PASSWORD_PROPERTY, propertiesWithRaw(LDAP_BIND_PASSWORD_PROPERTY));
        assertEquals(STORED_PASSWORD, new UserGroupSyncConfig(ldapBind).getLdapBindPassword());

        Properties policyMgr = withPair(POLICY_MGR_PASSWORD_PROPERTY, propertiesWithRaw(POLICY_MGR_PASSWORD_PROPERTY));
        policyMgr.setProperty(POLICY_MGR_KEYSTORE_PROPERTY, legacyStoreUrl);
        assertEquals(STORED_PASSWORD, new UserGroupSyncConfig(policyMgr).getPolicyMgrPassword());

        // the resolved value must not be written back into the properties
        assertEquals(RAW_PASSWORD, keyStore.getProperty(KEYSTORE_PASSWORD_PROPERTY));
        assertEquals(RAW_PASSWORD, trustStore.getProperty(TRUSTSTORE_PASSWORD_PROPERTY));
        assertEquals(RAW_PASSWORD, ldapBind.getProperty(LDAP_BIND_PASSWORD_PROPERTY));
        assertEquals(RAW_PASSWORD, policyMgr.getProperty(POLICY_MGR_PASSWORD_PROPERTY));

        assertTrue(warnings.isEmpty(), "no warning is expected when the pair resolves, got: " + warnings);
    }

    @Test
    void credentialFileOnlyWarnsOnceAndFallsBackToLegacyResult() {
        Properties keyStore = withCredentialFileOnly(KEYSTORE_PASSWORD_PROPERTY, propertiesWithRaw(KEYSTORE_PASSWORD_PROPERTY));
        keyStore.setProperty(LEGACY_CREDSTORE_PROPERTY, legacyStoreUrl);
        assertEquals(LEGACY_PASSWORD, new UserGroupSyncConfig(keyStore).getSSLKeyStorePathPassword());
        assertSingleWarningWithoutSecrets(KEYSTORE_PASSWORD_PROPERTY);

        warnings.clear();

        Properties ldapBind = withCredentialFileOnly(LDAP_BIND_PASSWORD_PROPERTY, propertiesWithRaw(LDAP_BIND_PASSWORD_PROPERTY));
        ldapBind.setProperty(LEGACY_CREDSTORE_PROPERTY, legacyStoreUrl);
        assertEquals(LEGACY_PASSWORD, new UserGroupSyncConfig(ldapBind).getLdapBindPassword());
        assertSingleWarningWithoutSecrets(LDAP_BIND_PASSWORD_PROPERTY);
    }

    @Test
    void aliasOnlyWarnsOnceAndFallsBackToLegacyResult() {
        Properties trustStore = withAliasOnly(TRUSTSTORE_PASSWORD_PROPERTY, propertiesWithRaw(TRUSTSTORE_PASSWORD_PROPERTY));
        trustStore.setProperty(LEGACY_CREDSTORE_PROPERTY, legacyStoreUrl);
        assertEquals(LEGACY_PASSWORD, new UserGroupSyncConfig(trustStore).getSSLTrustStorePathPassword());
        assertSingleWarningWithoutSecrets(TRUSTSTORE_PASSWORD_PROPERTY);

        warnings.clear();

        Properties policyMgr = withAliasOnly(POLICY_MGR_PASSWORD_PROPERTY, new Properties());
        policyMgr.setProperty(POLICY_MGR_KEYSTORE_PROPERTY, legacyStoreUrl);
        policyMgr.setProperty(POLICY_MGR_ALIAS_PROPERTY, LEGACY_POLICY_MGR_ALIAS);
        assertEquals(LEGACY_PASSWORD, new UserGroupSyncConfig(policyMgr).getPolicyMgrPassword());
        assertSingleWarningWithoutSecrets(POLICY_MGR_PASSWORD_PROPERTY);
    }

    @Test
    void storeMissWarnsOnceWithoutSecretsAndFallsBackToLegacyResult() {
        Properties keyStore = withMissingAlias(KEYSTORE_PASSWORD_PROPERTY, propertiesWithRaw(KEYSTORE_PASSWORD_PROPERTY));
        keyStore.setProperty(LEGACY_CREDSTORE_PROPERTY, legacyStoreUrl);
        assertEquals(LEGACY_PASSWORD, new UserGroupSyncConfig(keyStore).getSSLKeyStorePathPassword());
        assertSingleWarningWithoutSecrets(KEYSTORE_PASSWORD_PROPERTY);

        warnings.clear();

        Properties policyMgr = withMissingAlias(POLICY_MGR_PASSWORD_PROPERTY, new Properties());
        policyMgr.setProperty(POLICY_MGR_KEYSTORE_PROPERTY, legacyStoreUrl);
        policyMgr.setProperty(POLICY_MGR_ALIAS_PROPERTY, LEGACY_POLICY_MGR_ALIAS);
        assertEquals(LEGACY_PASSWORD, new UserGroupSyncConfig(policyMgr).getPolicyMgrPassword());
        assertSingleWarningWithoutSecrets(POLICY_MGR_PASSWORD_PROPERTY);
    }

    @Test
    void policyMgrFullPairWinsOverNonEmptyRawProperty() {
        Properties props = withPair(POLICY_MGR_PASSWORD_PROPERTY, propertiesWithRaw(POLICY_MGR_PASSWORD_PROPERTY));
        props.setProperty(POLICY_MGR_KEYSTORE_PROPERTY, legacyStoreUrl);

        assertEquals(STORED_PASSWORD, new UserGroupSyncConfig(props).getPolicyMgrPassword());
        assertTrue(warnings.isEmpty(), "no warning is expected when the pair wins over the raw property, got: " + warnings);
    }

    @Test
    void policyMgrFullPairWorksWithoutLegacyKeystore() {
        Properties props = withPair(POLICY_MGR_PASSWORD_PROPERTY, propertiesWithRaw(POLICY_MGR_PASSWORD_PROPERTY));

        assertEquals(STORED_PASSWORD, new UserGroupSyncConfig(props).getPolicyMgrPassword());
        assertTrue(warnings.isEmpty(), "no warning is expected when the pair resolves without a legacy keystore, got: " + warnings);
    }

    @Test
    void policyMgrNoPairAndNoKeystoreReturnsNull() {
        assertNull(new UserGroupSyncConfig(new Properties()).getPolicyMgrPassword());

        Properties withRawOnly = propertiesWithRaw(POLICY_MGR_PASSWORD_PROPERTY);
        assertNull(new UserGroupSyncConfig(withRawOnly).getPolicyMgrPassword());

        assertTrue(warnings.isEmpty(), "no warning is expected without a pair and a keystore, got: " + warnings);
    }

    private void assertSingleWarningWithoutSecrets(String propertyPrefix) {
        assertEquals(1, warnings.size(), "expected exactly one warning, got: " + warnings);

        String warning = warnings.get(0);
        assertTrue(warning.contains(propertyPrefix), "the warning must name the property prefix " + propertyPrefix + ": " + warning);
        assertFalse(warning.contains(RAW_PASSWORD), "the warning must not contain the raw password: " + warning);
        assertFalse(warning.contains(STORED_PASSWORD), "the warning must not contain the stored password: " + warning);
        assertFalse(warning.contains(LEGACY_PASSWORD), "the warning must not contain the legacy password: " + warning);
    }

    private static Properties propertiesWithRaw(String passwordProperty) {
        Properties props = new Properties();
        props.setProperty(passwordProperty, RAW_PASSWORD);

        return props;
    }

    private static Properties withLegacyCredstore(Properties props) {
        props.setProperty(LEGACY_CREDSTORE_PROPERTY, legacyStoreUrl);

        return props;
    }

    private static Properties withPair(String passwordProperty, Properties props) {
        props.setProperty(passwordProperty + CREDENTIAL_FILE_SUFFIX, pairStoreUrl);
        props.setProperty(passwordProperty + ALIAS_SUFFIX, PAIR_ALIAS);

        return props;
    }

    // half pair helpers: each side of the pair alone, so a full pair can never sneak in
    private static Properties withCredentialFileOnly(String passwordProperty, Properties props) {
        props.setProperty(passwordProperty + CREDENTIAL_FILE_SUFFIX, pairStoreUrl);

        return props;
    }

    private static Properties withAliasOnly(String passwordProperty, Properties props) {
        props.setProperty(passwordProperty + ALIAS_SUFFIX, PAIR_ALIAS);

        return props;
    }

    private static Properties withMissingAlias(String passwordProperty, Properties props) {
        props.setProperty(passwordProperty + CREDENTIAL_FILE_SUFFIX, pairStoreUrl);
        props.setProperty(passwordProperty + ALIAS_SUFFIX, MISSING_ALIAS);

        return props;
    }

    private static void createCredentialEntry(String url, String alias, String value) throws Exception {
        Configuration hadoopConf = new Configuration();
        hadoopConf.set(CredentialProviderFactory.CREDENTIAL_PROVIDER_PATH, url);

        CredentialProvider provider = CredentialProviderFactory.getProviders(hadoopConf).get(0);
        provider.createCredentialEntry(alias, value.toCharArray());
        provider.flush();
    }

}
