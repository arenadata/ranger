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

package org.apache.ranger.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.apache.ranger.common.PropertiesUtil;
import org.apache.ranger.security.standalone.StandaloneSecurityHandler;
import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * Verifies how {@link CLIUtil#authenticate()} resolves the optional {@code xa.cli.password.credential.alias}
 * against the admin-wide {@code ranger.credential.provider.path} store; the password is observed through the
 * mocked {@link StandaloneSecurityHandler} and warnings through a logback appender on CLIUtil's logger
 * (logback keeps loggers by name, so the appender always reaches the instance CLIUtil holds).
 */
public class CLIUtilCredentialPairTest {

    private static final String USER                   = "cliadmin";
    private static final String RAW_PASSWORD           = "raw-cli-secret";
    private static final String STORED_PASSWORD        = "stored-cli-secret";
    private static final String ALIAS                  = "xa.cli.password";
    private static final String MISSING_ALIAS          = "no.such.cli.alias";
    private static final String ALIAS_PROPERTY         = "xa.cli.password.credential.alias";
    private static final String PROVIDER_PATH_PROPERTY = "ranger.credential.provider.path";

    @ClassRule
    public static final TemporaryFolder TEMP_FOLDER = new TemporaryFolder();

    private static String storeUrl;

    private final List<String> warnings = new ArrayList<>();

    private Logger  cliLogger;
    private Level   originalLevel;
    private ListAppender<ILoggingEvent> appender;

    @Before
    public void setUp() throws Exception {
        if (storeUrl == null) {
            storeUrl = "localjceks://file/" + TEMP_FOLDER.newFile("ranger-cli-util-test.jceks").getAbsolutePath();
            createCredentialEntry(storeUrl, ALIAS, STORED_PASSWORD);
        }

        warnings.clear();

        cliLogger     = (Logger) LoggerFactory.getLogger(CLIUtil.class);
        originalLevel = cliLogger.getLevel();

        appender = new ListAppender<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                super.append(event);
                warnings.add(event.getFormattedMessage());
            }
        };

        appender.setContext(cliLogger.getLoggerContext());
        appender.start();

        cliLogger.addAppender(appender);
        cliLogger.setLevel(Level.WARN);
    }

    @After
    public void tearDown() {
        try {
            cliLogger.detachAppender(appender);
        } finally {
            appender.stop();
            cliLogger.setLevel(originalLevel);
        }
    }

    @Test
    public void aliasSetAndPresentResolvesPasswordFromStore() throws Exception {
        Map<String, String> properties = cliProperties();
        properties.put(ALIAS_PROPERTY, ALIAS);
        properties.put(PROVIDER_PATH_PROPERTY, storeUrl);

        assertEquals("the CLI must authenticate with the credential read from the store",
                STORED_PASSWORD, authenticateWith(properties));
        assertTrue("no warning is expected when the alias is resolved from the store, got: " + warnings, warnings.isEmpty());
    }

    @Test
    public void noAliasUsesRawPasswordWithoutWarning() throws Exception {
        Map<String, String> properties = cliProperties();
        properties.put(PROVIDER_PATH_PROPERTY, storeUrl);

        assertEquals("without a credential alias the raw password property must be used",
                RAW_PASSWORD, authenticateWith(properties));
        assertTrue("no warning is expected when the alias is not set, got: " + warnings, warnings.isEmpty());
    }

    @Test
    public void unknownAliasWarnsOnceAndFallsBackToRawPassword() throws Exception {
        Map<String, String> properties = cliProperties();
        properties.put(ALIAS_PROPERTY, MISSING_ALIAS);
        properties.put(PROVIDER_PATH_PROPERTY, storeUrl);

        assertEquals("a missing credential must fall back to the raw password property",
                RAW_PASSWORD, authenticateWith(properties));
        assertEquals("expected exactly one warning for a missing credential, got: " + warnings, 1, warnings.size());
        assertFalse("the warning must not contain the raw password: " + warnings.get(0), warnings.get(0).contains(RAW_PASSWORD));
        assertFalse("the warning must not contain the stored password: " + warnings.get(0), warnings.get(0).contains(STORED_PASSWORD));
    }

    // runs CLIUtil.authenticate() against the given PropertiesUtil properties and returns the password it logs in with
    private static String authenticateWith(Map<String, String> properties) throws Exception {
        try (MockedStatic<PropertiesUtil> propertiesUtil = mockStatic(PropertiesUtil.class)) {
            propertiesUtil.when(() -> PropertiesUtil.getProperty(anyString())).thenAnswer(invocation -> properties.get(invocation.getArgument(0)));
            propertiesUtil.when(() -> PropertiesUtil.getProperty(anyString(), anyString())).thenAnswer(invocation -> properties.getOrDefault(invocation.getArgument(0), invocation.getArgument(1)));

            StandaloneSecurityHandler securityHandler = mock(StandaloneSecurityHandler.class);
            CLIUtil cliUtil = new CLIUtil();
            cliUtil.securityHandler = securityHandler;

            cliUtil.authenticate();

            ArgumentCaptor<String> passwordCaptor = ArgumentCaptor.forClass(String.class);
            verify(securityHandler).login(eq(USER), passwordCaptor.capture(), isNull());

            return passwordCaptor.getValue();
        }
    }

    private static Map<String, String> cliProperties() {
        Map<String, String> properties = new HashMap<>();

        properties.put("xa.cli.user", USER);
        properties.put("xa.cli.password", RAW_PASSWORD);

        return properties;
    }

    private static void createCredentialEntry(String url, String alias, String value) throws Exception {
        Configuration hadoopConf = new Configuration();
        hadoopConf.set(CredentialProviderFactory.CREDENTIAL_PROVIDER_PATH, url);

        CredentialProvider provider = CredentialProviderFactory.getProviders(hadoopConf).get(0);
        provider.createCredentialEntry(alias, value.toCharArray());
        provider.flush();
    }

}
