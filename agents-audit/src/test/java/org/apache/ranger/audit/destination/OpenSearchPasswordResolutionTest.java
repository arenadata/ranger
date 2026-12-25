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

package org.apache.ranger.audit.destination;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.file.Files;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.Assert.assertEquals;

public class OpenSearchPasswordResolutionTest {
    private static final String PREFIX      = "xasecure.audit.destination.opensearch";
    private static final String ALIAS       = "os.audit.password";
    private static final String BLANK_ALIAS = "os.audit.password.blank";
    private static final String STORED   = "from-the-keystore";
    private static final String LITERAL  = "literal-in-xml";

    private static Path  keystoreFile;
    private static String keystoreUrl;

    @BeforeClass
    public static void createKeystore() throws Exception {
        keystoreFile = Files.createTempFile("ranger-audit-test", ".jceks");

        Files.delete(keystoreFile);

        keystoreUrl = "jceks://file" + keystoreFile.toAbsolutePath();

        Configuration conf = new Configuration();

        conf.set(CredentialProviderFactory.CREDENTIAL_PROVIDER_PATH, keystoreUrl);

        CredentialProvider provider = CredentialProviderFactory.getProviders(conf).get(0);

        provider.createCredentialEntry(ALIAS, STORED.toCharArray());
        // the store refuses an empty entry, so the blank case is whitespace
        provider.createCredentialEntry(BLANK_ALIAS, " ".toCharArray());
        provider.flush();
    }

    @AfterClass
    public static void deleteKeystore() throws Exception {
        Files.deleteIfExists(keystoreFile);
    }

    @Test
    public void testStoredPasswordReplacesTheLiteral() {
        assertEquals(STORED, OpenSearchAuditDestination.resolvePassword(LITERAL, keystoreUrl, ALIAS));
    }

    @Test
    public void testStoredPasswordIsUsedWithoutALiteral() {
        assertEquals(STORED, OpenSearchAuditDestination.resolvePassword("", keystoreUrl, ALIAS));
    }

    @Test
    public void testMissingAliasKeepsTheLiteral() {
        assertEquals(LITERAL, OpenSearchAuditDestination.resolvePassword(LITERAL, keystoreUrl, "no.such.alias"));
    }

    @Test
    public void testUnknownSchemeKeepsTheLiteral() {
        // a scheme the Hadoop credential factory does not know is not an error
        assertEquals(LITERAL, OpenSearchAuditDestination.resolvePassword(LITERAL, "nosuch://store", ALIAS));
    }

    @Test
    public void testHalfConfiguredPairKeepsTheLiteral() {
        assertEquals("only the provider is set", LITERAL, OpenSearchAuditDestination.resolvePassword(LITERAL, keystoreUrl, ""));
        assertEquals("only the alias is set",    LITERAL, OpenSearchAuditDestination.resolvePassword(LITERAL, "", ALIAS));
        assertEquals("blank values",             LITERAL, OpenSearchAuditDestination.resolvePassword(LITERAL, " ", null));
    }

    @Test
    public void testBlankStoredPasswordKeepsTheLiteral() {
        assertEquals(LITERAL, OpenSearchAuditDestination.resolvePassword(LITERAL, keystoreUrl, BLANK_ALIAS));
    }

    @Test
    public void testNoneDisablesTheProvider() {
        assertEquals(LITERAL, OpenSearchAuditDestination.resolvePassword(LITERAL, "NONE", ALIAS));
        assertEquals(LITERAL, OpenSearchAuditDestination.resolvePassword(LITERAL, keystoreUrl, "none"));
    }

    @Test
    public void testSurroundingWhitespaceIsTrimmed() {
        assertEquals(STORED, OpenSearchAuditDestination.resolvePassword(LITERAL, "  " + keystoreUrl + "  ", "  " + ALIAS + "  "));
    }

    @Test
    public void testInitReadsThePasswordUnderTheDestinationPrefix() throws Exception {
        Properties props = new Properties();

        props.setProperty(PREFIX + "." + OpenSearchAuditDestination.CONFIG_URLS, "NONE");
        props.setProperty(PREFIX + "." + OpenSearchAuditDestination.CONFIG_PASSWORD, LITERAL);
        props.setProperty(PREFIX + "." + OpenSearchAuditDestination.CONFIG_PASSWORD_CREDENTIAL_FILE, keystoreUrl);
        props.setProperty(PREFIX + "." + OpenSearchAuditDestination.CONFIG_PASSWORD_ALIAS, ALIAS);

        OpenSearchAuditDestination destination = new OpenSearchAuditDestination();

        destination.init(props, PREFIX);

        Field password = OpenSearchAuditDestination.class.getDeclaredField("password");

        password.setAccessible(true);

        assertEquals(STORED, password.get(destination));
    }

    @Test
    public void testNoProviderKeepsTheLiteral() {
        assertEquals(LITERAL, OpenSearchAuditDestination.resolvePassword(LITERAL, "", ""));
        assertEquals(LITERAL, OpenSearchAuditDestination.resolvePassword(LITERAL, null, null));
        assertEquals("an unset password stays empty", "", OpenSearchAuditDestination.resolvePassword("", "", ""));
    }
}
