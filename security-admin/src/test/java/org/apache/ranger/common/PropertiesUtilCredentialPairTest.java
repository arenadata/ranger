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

package org.apache.ranger.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Verifies how {@link PropertiesUtil#processProperties} resolves the optional password.credential.file /
 * password.alias pairs of the Admin TLS store passwords; the shared resolver contract is pinned in agents-cred.
 */
public class PropertiesUtilCredentialPairTest {

    private static final String TRUSTSTORE_FILE_PROPERTY            = "ranger.truststore.file";
    private static final String TRUSTSTORE_PASSWORD_PROPERTY        = "ranger.truststore.password";
    private static final String TRUSTSTORE_CREDENTIAL_FILE_PROPERTY = TRUSTSTORE_PASSWORD_PROPERTY + ".credential.file";
    private static final String TRUSTSTORE_ALIAS_PROPERTY           = TRUSTSTORE_PASSWORD_PROPERTY + ".alias";
    private static final String TRUSTSTORE_LEGACY_ALIAS_PROPERTY    = "ranger.truststore.alias";
    private static final String TRUSTSTORE_SYSTEM_PROPERTY          = "javax.net.ssl.trustStorePassword";
    private static final String KEYSTORE_FILE_PROPERTY              = "ranger.keystore.file";
    private static final String KEYSTORE_PASSWORD_PROPERTY          = "ranger.keystore.password";
    private static final String KEYSTORE_CREDENTIAL_FILE_PROPERTY   = KEYSTORE_PASSWORD_PROPERTY + ".credential.file";
    private static final String KEYSTORE_ALIAS_PROPERTY             = KEYSTORE_PASSWORD_PROPERTY + ".alias";
    private static final String KEYSTORE_SYSTEM_PROPERTY            = "javax.net.ssl.keyStorePassword";
    private static final String PROVIDER_PATH_PROPERTY              = "ranger.credential.provider.path";

    private static final String TRUSTSTORE_PATH_SYSTEM_PROPERTY = "javax.net.ssl.trustStore";
    private static final String TRUSTSTORE_TYPE_SYSTEM_PROPERTY = "javax.net.ssl.trustStoreType";
    private static final String KEYSTORE_PATH_SYSTEM_PROPERTY   = "javax.net.ssl.keyStore";
    private static final String KEYSTORE_TYPE_SYSTEM_PROPERTY   = "javax.net.ssl.keyStoreType";

    // {passwordProperty, credentialFileProperty, aliasProperty, systemProperty (null if none), pair alias, fileProperty (null if none)}
    private static final String[][] PAIR_SITES = {
            {TRUSTSTORE_PASSWORD_PROPERTY, TRUSTSTORE_CREDENTIAL_FILE_PROPERTY, TRUSTSTORE_ALIAS_PROPERTY, TRUSTSTORE_SYSTEM_PROPERTY, "tls.truststore.password", TRUSTSTORE_FILE_PROPERTY},
            {KEYSTORE_PASSWORD_PROPERTY, KEYSTORE_CREDENTIAL_FILE_PROPERTY, KEYSTORE_ALIAS_PROPERTY, KEYSTORE_SYSTEM_PROPERTY, "tls.keystore.password", KEYSTORE_FILE_PROPERTY},
            {"ranger.unixauth.keystore.password", "ranger.unixauth.keystore.password.credential.file", "ranger.unixauth.keystore.password.alias", null, "tls.unixauth.keystore.password", null},
            {"ranger.unixauth.truststore.password", "ranger.unixauth.truststore.password.credential.file", "ranger.unixauth.truststore.password.alias", null, "tls.unixauth.truststore.password", null},
    };

    /** Every {@code propertiesMap} key the tests exercise; snapshot-protected and purged around each test. */
    private static final String[] PROPERTIES_MAP_KEYS_TOUCHED;

    static {
        List<String> keys = new ArrayList<>();
        for (String[] site : PAIR_SITES) {
            keys.add(site[0]);
            keys.add(site[1]);
            keys.add(site[2]);
            if (site[5] != null) {
                keys.add(site[5]);
            }
        }
        keys.add(TRUSTSTORE_LEGACY_ALIAS_PROPERTY);
        keys.add(PROVIDER_PATH_PROPERTY);
        PROPERTIES_MAP_KEYS_TOUCHED = keys.toArray(new String[0]);
    }

    private static final String[] SYSTEM_PROPERTIES_TOUCHED = {
            TRUSTSTORE_SYSTEM_PROPERTY, KEYSTORE_SYSTEM_PROPERTY,
            TRUSTSTORE_PATH_SYSTEM_PROPERTY, TRUSTSTORE_TYPE_SYSTEM_PROPERTY,
            KEYSTORE_PATH_SYSTEM_PROPERTY, KEYSTORE_TYPE_SYSTEM_PROPERTY
    };

    private static final String LEGACY_TRUSTSTORE_ALIAS = "legacy.truststore.password";
    private static final String MISSING_ALIAS           = "no.such.tls.alias";
    private static final String RAW_PASSWORD            = "raw-tls-secret";
    private static final String STORED_PASSWORD         = "stored-tls-secret";
    private static final String LEGACY_PASSWORD         = "legacy-tls-secret";

    private static final AtomicInteger STORE_FILE_COUNTER = new AtomicInteger();

    @ClassRule
    public static final TemporaryFolder TEMP_FOLDER = new TemporaryFolder();

    private static String pairStoreUrl;
    private static String legacyStoreUrl;

    /** Formatted messages of the WARN events recorded for the PropertiesUtil logger; cleared before each test. */
    private final List<String> warnings = new ArrayList<>();

    private Map<String, String> originalPropertiesMap;
    private Map<String, String> originalSystemProperties;

    private Logger                      propertiesUtilLogger;
    private Level                       originalLevel;
    private ListAppender<ILoggingEvent> appender;

    @Before
    public void setUp() throws Exception {
        if (pairStoreUrl == null) {
            pairStoreUrl = "localjceks://file/" + TEMP_FOLDER.newFile("ranger-properties-util-test-pair-store.jceks").getAbsolutePath();
            for (String[] site : PAIR_SITES) {
                createCredentialEntry(pairStoreUrl, site[4], STORED_PASSWORD);
            }

            legacyStoreUrl = "localjceks://file/" + TEMP_FOLDER.newFile("ranger-properties-util-test-legacy-store.jceks").getAbsolutePath();
            createCredentialEntry(legacyStoreUrl, LEGACY_TRUSTSTORE_ALIAS, LEGACY_PASSWORD);
        }

        warnings.clear();

        Map<String, String> currentMap = PropertiesUtil.getPropertiesMap();
        originalPropertiesMap = new HashMap<>(currentMap);
        for (String key : PROPERTIES_MAP_KEYS_TOUCHED) {
            currentMap.remove(key);
        }

        originalSystemProperties = new HashMap<>();
        for (String propertyName : SYSTEM_PROPERTIES_TOUCHED) {
            String value = System.getProperty(propertyName);
            if (value != null) {
                originalSystemProperties.put(propertyName, value);
            }
        }

        propertiesUtilLogger = (Logger) LoggerFactory.getLogger(PropertiesUtil.class);
        originalLevel        = propertiesUtilLogger.getLevel();

        appender = new ListAppender<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                super.append(event);
                if (Level.WARN.equals(event.getLevel())) {
                    warnings.add(event.getFormattedMessage());
                }
            }
        };

        appender.setContext(propertiesUtilLogger.getLoggerContext());
        appender.start();

        propertiesUtilLogger.addAppender(appender);
        propertiesUtilLogger.setLevel(Level.WARN);
    }

    @After
    public void tearDown() {
        try {
            propertiesUtilLogger.detachAppender(appender);

            Map<String, String> map = PropertiesUtil.getPropertiesMap();
            List<String> addedKeys = new ArrayList<>();
            for (String key : map.keySet()) {
                if (!originalPropertiesMap.containsKey(key)) {
                    addedKeys.add(key);
                }
            }
            for (String key : addedKeys) {
                map.remove(key);
            }
            map.putAll(originalPropertiesMap);

            for (String propertyName : SYSTEM_PROPERTIES_TOUCHED) {
                String originalValue = originalSystemProperties.get(propertyName);
                if (originalValue == null) {
                    System.clearProperty(propertyName);
                } else {
                    System.setProperty(propertyName, originalValue);
                }
            }
        } finally {
            appender.stop();
            propertiesUtilLogger.setLevel(originalLevel);
        }
    }

    @Test
    public void pairHitReplacesPasswordInMapPropsAndSystemProperty() throws Exception {
        for (String[] site : PAIR_SITES) {
            Properties props = siteProperties(site);
            props.setProperty(site[1], pairStoreUrl);
            props.setProperty(site[2], site[4]);

            processProperties(props);

            assertPassword(site, props, STORED_PASSWORD, "the pair hit must replace the password of " + site[0] + " with the credential from the store");
        }
    }

    @Test
    public void noPairKeepsRawPasswordInMapPropsAndSystemProperty() throws Exception {
        for (String[] site : PAIR_SITES) {
            Properties props = siteProperties(site);

            processProperties(props);

            assertPassword(site, props, RAW_PASSWORD, "without a credential pair the raw password of " + site[0] + " must be kept");
        }
        assertTrue("no warning is expected when no pair is set, got: " + warnings, warnings.isEmpty());
    }

    @Test
    public void truststoreFullPairWinsOverWorkingLegacyAlias() throws Exception {
        Properties props = truststoreProperties();
        props.setProperty(PROVIDER_PATH_PROPERTY, legacyStoreUrl);
        props.setProperty(TRUSTSTORE_LEGACY_ALIAS_PROPERTY, LEGACY_TRUSTSTORE_ALIAS);
        props.setProperty(TRUSTSTORE_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        props.setProperty(TRUSTSTORE_ALIAS_PROPERTY, PAIR_SITES[0][4]);

        processProperties(props);

        assertPassword(PAIR_SITES[0], props, STORED_PASSWORD, "a full pair must win over a working legacy alias");
        assertEquals("no warning is expected when the pair wins, got: " + warnings, 0, warnings.size());
    }

    @Test
    public void truststoreHalfPairKeepsWorkingLegacyAliasValueWithOneWarning() throws Exception {
        Properties props = truststoreProperties();
        props.setProperty(PROVIDER_PATH_PROPERTY, legacyStoreUrl);
        props.setProperty(TRUSTSTORE_LEGACY_ALIAS_PROPERTY, LEGACY_TRUSTSTORE_ALIAS);
        props.setProperty(TRUSTSTORE_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);

        processProperties(props);

        assertPassword(PAIR_SITES[0], props, LEGACY_PASSWORD, "a half pair must keep the working legacy alias value");
        assertSingleWarningWithoutSecrets();
    }

    @Test
    public void truststoreStoreMissKeepsWorkingLegacyAliasValueWithOneWarning() throws Exception {
        Properties props = truststoreProperties();
        props.setProperty(PROVIDER_PATH_PROPERTY, legacyStoreUrl);
        props.setProperty(TRUSTSTORE_LEGACY_ALIAS_PROPERTY, LEGACY_TRUSTSTORE_ALIAS);
        props.setProperty(TRUSTSTORE_CREDENTIAL_FILE_PROPERTY, pairStoreUrl);
        props.setProperty(TRUSTSTORE_ALIAS_PROPERTY, MISSING_ALIAS);

        processProperties(props);

        assertPassword(PAIR_SITES[0], props, LEGACY_PASSWORD, "a missing credential must keep the working legacy alias value");
        assertSingleWarningWithoutSecrets();
    }

    private void assertPassword(String[] site, Properties props, String expected, String message) {
        assertEquals(message + " in propertiesMap", expected, PropertiesUtil.getPropertiesMap().get(site[0]));
        assertEquals(message + " in props", expected, props.getProperty(site[0]));
        if (site[3] != null) {
            assertEquals(message + " in the system property", expected, System.getProperty(site[3]));
        }
    }

    private void assertSingleWarningWithoutSecrets() {
        assertEquals("expected exactly one warning, got: " + warnings, 1, warnings.size());
        assertFalse("the warning must not contain the raw password: " + warnings.get(0), warnings.get(0).contains(RAW_PASSWORD));
        assertFalse("the warning must not contain the stored password: " + warnings.get(0), warnings.get(0).contains(STORED_PASSWORD));
        assertFalse("the warning must not contain the legacy password: " + warnings.get(0), warnings.get(0).contains(LEGACY_PASSWORD));
    }

    private void processProperties(Properties props) throws Exception {
        new PropertiesUtil().processProperties(new DefaultListableBeanFactory(), props);
    }

    private static Properties truststoreProperties() throws Exception {
        return siteProperties(PAIR_SITES[0]);
    }

    private static Properties siteProperties(String[] site) throws Exception {
        Properties props = new Properties();
        props.setProperty(site[0], RAW_PASSWORD);

        if (site[5] != null) { // the truststore/keystore blocks only run when their store file property is present
            String suffix = site[0].contains("truststore") ? "truststore" : "keystore";
            props.setProperty(site[5], TEMP_FOLDER.newFile(suffix + "-" + STORE_FILE_COUNTER.incrementAndGet() + ".jks").getAbsolutePath());
        }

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
