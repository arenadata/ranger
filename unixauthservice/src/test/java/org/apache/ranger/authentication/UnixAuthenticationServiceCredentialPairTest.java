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

package org.apache.ranger.authentication;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
 * Verifies how {@link UnixAuthenticationService} resolves the keystore and truststore passwords of its
 * TLS listener from the optional ranger.usersync.keystore.password / ranger.usersync.truststore.password
 * credential pairs before the legacy credstore file read; the shared resolver contract is pinned in
 * agents-cred. Each test drives {@code resolveStorePasswords} with its own Properties, so the service is
 * never started. The keystore and truststore sites use distinct aliases and passwords, so a mix-up
 * between the two sites cannot pass unnoticed.
 */
public class UnixAuthenticationServiceCredentialPairTest {

    private static final String KEYSTORE_PASSWORD_PROPERTY   = "ranger.usersync.keystore.password";
    private static final String TRUSTSTORE_PASSWORD_PROPERTY = "ranger.usersync.truststore.password";

    private static final String CREDENTIAL_FILE_SUFFIX = ".credential.file";
    private static final String ALIAS_SUFFIX           = ".alias";

    private static final String CREDSTORE_FILENAME_PROPERTY = "ranger.usersync.credstore.filename";

    private static final String PAIR_KEYSTORE_ALIAS   = "Usersync.Key.Password";   // mixed case on purpose
    private static final String PAIR_TRUSTSTORE_ALIAS = "Usersync.Trust.Password"; // mixed case on purpose
    private static final String MISSING_ALIAS         = "no.such.unixauth.alias";

    // the legacy aliases the service resolves against the legacy credstore file; CredentialReader lower-cases them
    private static final String LEGACY_SSL_KEY_ALIAS   = "usersync.ssl.key.password";
    private static final String LEGACY_SSL_TRUST_ALIAS = "usersync.ssl.truststore.password";

    private static final String STORED_KEYSTORE_PASSWORD   = "stored-keystore-secret";
    private static final String STORED_TRUSTSTORE_PASSWORD = "stored-truststore-secret";
    private static final String LEGACY_KEYSTORE_PASSWORD   = "legacy-keystore-secret";
    private static final String LEGACY_TRUSTSTORE_PASSWORD = "legacy-truststore-secret";

    @TempDir
    static Path tempDir;

    private static String pairStoreUrl;
    private static String legacyStorePath;
    private static String missingLegacyStorePath;

    /** Formatted messages of the WARN events recorded for the UnixAuthenticationService logger; cleared before each test. */
    private final List<String> warnings = new ArrayList<>();

    private Logger                      serviceLogger;
    private Level                       originalLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeAll
    static void createCredentialStores() throws Exception {
        pairStoreUrl = "localjceks://file/" + tempDir.resolve("ranger-unixauth-pair-store.jceks").toAbsolutePath();
        createCredentialEntry(pairStoreUrl, PAIR_KEYSTORE_ALIAS, STORED_KEYSTORE_PASSWORD);
        createCredentialEntry(pairStoreUrl, PAIR_TRUSTSTORE_ALIAS, STORED_TRUSTSTORE_PASSWORD);

        // the legacy credstore is read as a plain file path, so it is created as a jceks://file store
        legacyStorePath = tempDir.resolve("ranger-unixauth-legacy-store.jceks").toAbsolutePath().toString();
        createCredentialEntry("jceks://file" + legacyStorePath, LEGACY_SSL_KEY_ALIAS, LEGACY_KEYSTORE_PASSWORD);
        createCredentialEntry("jceks://file" + legacyStorePath, LEGACY_SSL_TRUST_ALIAS, LEGACY_TRUSTSTORE_PASSWORD);

        missingLegacyStorePath = tempDir.resolve("ranger-unixauth-missing-store.jceks").toAbsolutePath().toString();
    }

    @BeforeEach
    void setUp() {
        warnings.clear();

        serviceLogger = (Logger) LoggerFactory.getLogger(UnixAuthenticationService.class);
        originalLevel = serviceLogger.getLevel();

        appender = new ListAppender<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                super.append(event);
                if (Level.WARN.equals(event.getLevel())) {
                    warnings.add(event.getFormattedMessage());
                }
            }
        };

        appender.setContext(serviceLogger.getLoggerContext());
        appender.start();

        serviceLogger.addAppender(appender);
        serviceLogger.setLevel(Level.WARN);
    }

    @AfterEach
    void tearDown() {
        try {
            serviceLogger.detachAppender(appender);
        } finally {
            appender.stop();
            serviceLogger.setLevel(originalLevel);
        }
    }

    @Test
    void noPairReadsLegacyCredstoreWithoutWarnings() {
        Properties props = legacyCredstoreProperties();

        UnixAuthenticationService service = new UnixAuthenticationService();
        service.resolveStorePasswords(props);

        assertEquals(LEGACY_KEYSTORE_PASSWORD, service.keyStorePathPassword, "without a pair the keystore password must come from the legacy credstore");
        assertEquals(LEGACY_TRUSTSTORE_PASSWORD, service.trustStorePathPassword, "without a pair the truststore password must come from the legacy credstore");
        assertTrue(warnings.isEmpty(), "no warning is expected when no pair is set, got: " + warnings);
    }

    @Test
    void noPairAndMissingCredstoreFilenameThrows() {
        UnixAuthenticationService service = new UnixAuthenticationService();

        RuntimeException exception = assertThrows(RuntimeException.class, () -> service.resolveStorePasswords(new Properties()));
        assertTrue(exception.getMessage().contains("Credential file is not defined"), "the legacy error must be kept: " + exception.getMessage());
        assertTrue(warnings.isEmpty(), "no warning is expected for the legacy error, got: " + warnings);
        assertNull(service.keyStorePathPassword, "a thrown precondition must leave the keystore password untouched");
        assertNull(service.trustStorePathPassword, "a thrown precondition must leave the truststore password untouched");
    }

    @Test
    void fullPairYieldsStoredPasswordsWhenCredstoreFilenameIsAbsent() {
        Properties props = new Properties();
        putPair(KEYSTORE_PASSWORD_PROPERTY, PAIR_KEYSTORE_ALIAS, props);
        putPair(TRUSTSTORE_PASSWORD_PROPERTY, PAIR_TRUSTSTORE_ALIAS, props);

        UnixAuthenticationService service = new UnixAuthenticationService();
        service.resolveStorePasswords(props);

        assertEquals(STORED_KEYSTORE_PASSWORD, service.keyStorePathPassword, "the keystore password must come from the credential store");
        assertEquals(STORED_TRUSTSTORE_PASSWORD, service.trustStorePathPassword, "the truststore password must come from the credential store");
        assertTrue(warnings.isEmpty(), "no warning is expected when the pairs resolve, got: " + warnings);
    }

    @Test
    void halfPairWarnsOnceAndFallsBackToLegacyResult() {
        // the keystore pair misses its alias property: one warning, both passwords from the legacy credstore
        Properties keystoreHalfPair = putCredentialFileOnly(KEYSTORE_PASSWORD_PROPERTY, legacyCredstoreProperties());

        UnixAuthenticationService service = new UnixAuthenticationService();
        service.resolveStorePasswords(keystoreHalfPair);

        assertEquals(LEGACY_KEYSTORE_PASSWORD, service.keyStorePathPassword, "a half pair must fall back to the legacy credstore read");
        assertEquals(LEGACY_TRUSTSTORE_PASSWORD, service.trustStorePathPassword, "the untouched truststore password must come from the legacy credstore");
        assertSingleWarningWithoutSecrets(KEYSTORE_PASSWORD_PROPERTY);

        // the truststore pair misses its credential file property: one warning, both passwords from the legacy credstore
        warnings.clear();

        Properties truststoreHalfPair = putAliasOnly(TRUSTSTORE_PASSWORD_PROPERTY, PAIR_TRUSTSTORE_ALIAS, legacyCredstoreProperties());

        UnixAuthenticationService service2 = new UnixAuthenticationService();
        service2.resolveStorePasswords(truststoreHalfPair);

        assertEquals(LEGACY_KEYSTORE_PASSWORD, service2.keyStorePathPassword, "the untouched keystore password must come from the legacy credstore");
        assertEquals(LEGACY_TRUSTSTORE_PASSWORD, service2.trustStorePathPassword, "a half pair must fall back to the legacy credstore read");
        assertSingleWarningWithoutSecrets(TRUSTSTORE_PASSWORD_PROPERTY);
    }

    @Test
    void mixedModeResolvesEachPasswordFromItsOwnSourceWithoutWarnings() {
        // the keystore password comes from the pair, the truststore password from the legacy credstore
        Properties keystoreFromPair = putPair(KEYSTORE_PASSWORD_PROPERTY, PAIR_KEYSTORE_ALIAS, legacyCredstoreProperties());

        UnixAuthenticationService service = new UnixAuthenticationService();
        service.resolveStorePasswords(keystoreFromPair);

        assertEquals(STORED_KEYSTORE_PASSWORD, service.keyStorePathPassword, "the keystore password must come from the credential store");
        assertEquals(LEGACY_TRUSTSTORE_PASSWORD, service.trustStorePathPassword, "the truststore password must come from the legacy credstore");
        assertTrue(warnings.isEmpty(), "no warning is expected in mixed mode, got: " + warnings);

        warnings.clear();

        // the reverse: the truststore password comes from the pair, the keystore password from the legacy credstore
        Properties truststoreFromPair = putPair(TRUSTSTORE_PASSWORD_PROPERTY, PAIR_TRUSTSTORE_ALIAS, legacyCredstoreProperties());

        UnixAuthenticationService service2 = new UnixAuthenticationService();
        service2.resolveStorePasswords(truststoreFromPair);

        assertEquals(LEGACY_KEYSTORE_PASSWORD, service2.keyStorePathPassword, "the keystore password must come from the legacy credstore");
        assertEquals(STORED_TRUSTSTORE_PASSWORD, service2.trustStorePathPassword, "the truststore password must come from the credential store");
        assertTrue(warnings.isEmpty(), "no warning is expected in mixed mode, got: " + warnings);
    }

    @Test
    void storeMissWarnsOncePerPairAndFallsBackToLegacyResult() {
        Properties props = putMissingAliasPair(KEYSTORE_PASSWORD_PROPERTY, legacyCredstoreProperties());
        putMissingAliasPair(TRUSTSTORE_PASSWORD_PROPERTY, props);

        UnixAuthenticationService service = new UnixAuthenticationService();
        service.resolveStorePasswords(props);

        assertEquals(LEGACY_KEYSTORE_PASSWORD, service.keyStorePathPassword, "a store miss must fall back to the legacy credstore read");
        assertEquals(LEGACY_TRUSTSTORE_PASSWORD, service.trustStorePathPassword, "a store miss must fall back to the legacy credstore read");
        assertEquals(2, warnings.size(), "expected exactly one warning per unresolved pair, got: " + warnings);

        for (String warning : warnings) {
            assertFalse(warning.contains(STORED_KEYSTORE_PASSWORD), "the warning must not contain the stored keystore password: " + warning);
            assertFalse(warning.contains(STORED_TRUSTSTORE_PASSWORD), "the warning must not contain the stored truststore password: " + warning);
            assertFalse(warning.contains(LEGACY_KEYSTORE_PASSWORD), "the warning must not contain the legacy keystore password: " + warning);
            assertFalse(warning.contains(LEGACY_TRUSTSTORE_PASSWORD), "the warning must not contain the legacy truststore password: " + warning);
        }
        assertTrue(warnings.get(0).contains(KEYSTORE_PASSWORD_PROPERTY), "the first warning must name the keystore property prefix: " + warnings.get(0));
        assertTrue(warnings.get(1).contains(TRUSTSTORE_PASSWORD_PROPERTY), "the second warning must name the truststore property prefix: " + warnings.get(1));
    }

    @Test
    void missingLegacyCredstoreFileWithUnresolvedPasswordLeavesFieldsNull() {
        // the truststore pair resolves, the keystore half pair does not: the legacy credstore file is needed
        // but missing, so the preconditions throw and both password fields must stay untouched (null)
        Properties props = putCredentialFileOnly(KEYSTORE_PASSWORD_PROPERTY, legacyCredstoreProperties(missingLegacyStorePath));
        putPair(TRUSTSTORE_PASSWORD_PROPERTY, PAIR_TRUSTSTORE_ALIAS, props);

        UnixAuthenticationService service = new UnixAuthenticationService();

        RuntimeException exception = assertThrows(RuntimeException.class, () -> service.resolveStorePasswords(props));
        assertTrue(exception.getMessage().contains("does not exists"), "the missing file precondition must fire: " + exception.getMessage());
        assertNull(service.keyStorePathPassword, "the unresolved keystore password must not be left as the resolver sentinel");
        assertNull(service.trustStorePathPassword, "the resolved truststore password must not be written when the legacy block throws");
        assertEquals(1, warnings.size(), "expected exactly one warning for the unresolved keystore pair, got: " + warnings);
    }

    private void assertSingleWarningWithoutSecrets(String propertyPrefix) {
        assertEquals(1, warnings.size(), "expected exactly one warning, got: " + warnings);

        String warning = warnings.get(0);
        assertTrue(warning.contains(propertyPrefix), "the warning must name the property prefix " + propertyPrefix + ": " + warning);
        assertFalse(warning.contains(STORED_KEYSTORE_PASSWORD), "the warning must not contain the stored keystore password: " + warning);
        assertFalse(warning.contains(STORED_TRUSTSTORE_PASSWORD), "the warning must not contain the stored truststore password: " + warning);
        assertFalse(warning.contains(LEGACY_KEYSTORE_PASSWORD), "the warning must not contain the legacy keystore password: " + warning);
        assertFalse(warning.contains(LEGACY_TRUSTSTORE_PASSWORD), "the warning must not contain the legacy truststore password: " + warning);
    }

    private static Properties legacyCredstoreProperties() {
        return legacyCredstoreProperties(legacyStorePath);
    }

    private static Properties legacyCredstoreProperties(String credstorePath) {
        Properties props = new Properties();
        props.setProperty(CREDSTORE_FILENAME_PROPERTY, credstorePath);

        return props;
    }

    private static Properties putPair(String passwordProperty, String alias, Properties props) {
        props.setProperty(passwordProperty + CREDENTIAL_FILE_SUFFIX, pairStoreUrl);
        props.setProperty(passwordProperty + ALIAS_SUFFIX, alias);

        return props;
    }

    // half pair helpers: each side of the pair alone, so a full pair can never sneak in
    private static Properties putCredentialFileOnly(String passwordProperty, Properties props) {
        props.setProperty(passwordProperty + CREDENTIAL_FILE_SUFFIX, pairStoreUrl);

        return props;
    }

    private static Properties putAliasOnly(String passwordProperty, String alias, Properties props) {
        props.setProperty(passwordProperty + ALIAS_SUFFIX, alias);

        return props;
    }

    private static Properties putMissingAliasPair(String passwordProperty, Properties props) {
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
