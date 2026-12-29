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

package org.apache.ranger.resource.mapper.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.File;
import java.util.List;
import java.util.stream.Collectors;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

/**
 * Verifies that {@link ResourceMappingManagerConfig#getDbConfig()} takes the ranger.rmm.db.password
 * from its optional credential.file / alias pair when present and keeps the password property
 * (also inside the configuration itself) otherwise; the resolver contract is pinned in agents-cred.
 */
class ResourceMappingManagerConfigCredentialPairTest {

    private static final String ALIAS           = "rmm.db.password";
    private static final String RAW_PASSWORD    = "raw-db-secret";
    private static final String STORED_PASSWORD = "stored-db-secret";

    @TempDir
    static File tempDir;

    private static String storeUrl;

    @BeforeAll
    public static void setUpClass() throws Exception {
        storeUrl = "localjceks://file/" + new File(tempDir, "ranger-rmm-db-test.jceks").getAbsolutePath();

        Configuration hadoopConf = new Configuration();
        hadoopConf.set(CredentialProviderFactory.CREDENTIAL_PROVIDER_PATH, storeUrl);

        CredentialProvider provider = CredentialProviderFactory.getProviders(hadoopConf).get(0);
        provider.createCredentialEntry(ALIAS, STORED_PASSWORD.toCharArray());
        provider.flush();
    }

    // Both properties of the pair are set: the pool must connect with the credential from the store,
    // and the store value must not replace the password property in the configuration itself.
    @Test
    public void testFullPairYieldsStoredPassword() {
        ResourceMappingManagerConfig config = createConfig();
        config.set(ConfigurationKeys.DB_PASSWORD_CREDENTIAL_FILE, storeUrl);
        config.set(ConfigurationKeys.DB_PASSWORD_ALIAS, ALIAS);

        assertEquals(STORED_PASSWORD, config.getDbConfig().getPassword());
        assertEquals(RAW_PASSWORD, config.get(ConfigurationKeys.DB_PASSWORD));
    }

    // Without the pair the password property is used as before.
    @Test
    public void testNoPairReturnsRawPassword() {
        assertEquals(RAW_PASSWORD, createConfig().getDbConfig().getPassword());
    }

    // Without the pair an absent password property must still abort the startup with the same
    // exception as before and without any warning.
    @Test
    public void testNoPairWithoutPasswordKeyThrows() {
        ResourceMappingManagerConfig config = createConfig();
        config.unset(ConfigurationKeys.DB_PASSWORD);

        try (ConfigWarningCaptor captor = new ConfigWarningCaptor()) {
IllegalArgumentException missing = assertThrows(IllegalArgumentException.class, config::getDbConfig);
            assertEquals("Missing required option: " + ConfigurationKeys.DB_PASSWORD, missing.getMessage());

            assertEquals(0, captor.warnings().size(), "no warning must be logged without the credential pair");
        }
    }

    // Without the pair an empty password property stays a legal (empty) password.
    @Test
    public void testNoPairWithEmptyPasswordKeyYieldsEmptyPassword() {
        ResourceMappingManagerConfig config = createConfig();
        config.set(ConfigurationKeys.DB_PASSWORD, "");

        assertEquals("", config.getDbConfig().getPassword());
    }

    // Full pair and no password property: the credential from the store is used, the startup is not aborted.
    @Test
    public void testStoredPasswordUsedWhenPasswordKeyAbsent() {
        ResourceMappingManagerConfig config = createConfig();
        config.unset(ConfigurationKeys.DB_PASSWORD);
        config.set(ConfigurationKeys.DB_PASSWORD_CREDENTIAL_FILE, storeUrl);
        config.set(ConfigurationKeys.DB_PASSWORD_ALIAS, ALIAS);

        assertEquals(STORED_PASSWORD, config.getDbConfig().getPassword());
    }

    // Full pair and an empty password property: the credential from the store is used.
    @Test
    public void testStoredPasswordUsedWhenPasswordKeyIsEmpty() {
        ResourceMappingManagerConfig config = createConfig();
        config.set(ConfigurationKeys.DB_PASSWORD, "");
        config.set(ConfigurationKeys.DB_PASSWORD_CREDENTIAL_FILE, storeUrl);
        config.set(ConfigurationKeys.DB_PASSWORD_ALIAS, ALIAS);

        assertEquals(STORED_PASSWORD, config.getDbConfig().getPassword());
    }

    // Incomplete pair and no password property: exactly one warning is logged, then the startup
    // is aborted with the same exception as without the pair at all.
    @Test
    public void testIncompletePairWithoutPasswordKeyLogsWarningThenThrows() {
        ResourceMappingManagerConfig config = createConfig();
        config.unset(ConfigurationKeys.DB_PASSWORD);
        config.set(ConfigurationKeys.DB_PASSWORD_ALIAS, ALIAS); // incomplete pair: the alias without the credential file

        try (ConfigWarningCaptor captor = new ConfigWarningCaptor()) {
IllegalArgumentException missing = assertThrows(IllegalArgumentException.class, config::getDbConfig);
            assertEquals("Missing required option: " + ConfigurationKeys.DB_PASSWORD, missing.getMessage());

            List<String> warnings = captor.warnings();

            assertEquals(1, warnings.size(), "exactly one warning must be logged for the incomplete pair");
        }
    }

    private ResourceMappingManagerConfig createConfig() {
        ResourceMappingManagerConfig config = new ResourceMappingManagerConfig();

        config.set(ConfigurationKeys.DB_DRIVER_CLASSNAME, "org.postgresql.Driver");
        config.set(ConfigurationKeys.DB_JDBC_URL, "jdbc:postgresql://localhost:5432/ranger");
        config.set(ConfigurationKeys.DB_USERNAME, "rangeradmin");
        config.set(ConfigurationKeys.DB_PASSWORD, RAW_PASSWORD);

        return config;
    }

    // captures the warnings logged through the config's own logger while it is open
    private static final class ConfigWarningCaptor implements AutoCloseable {
        private final Logger                      log     = (Logger) LoggerFactory.getLogger(ResourceMappingManagerConfig.class);
        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

        private ConfigWarningCaptor() {
            appender.start();
            log.addAppender(appender);
        }

        private List<String> warnings() {
            return appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.toList());
        }

        @Override
        public void close() {
            log.detachAppender(appender);
            appender.stop();
        }
    }
}
