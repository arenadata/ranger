/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.  The
 * ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.hadoop.crypto.key;

import java.nio.file.Path;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies that {@link RangerKMSDB} resolves both SSL password properties (keystore and
 * truststore prefixes) through their optional credential.file / alias pairs; the resolver
 * contract itself is pinned in agents-cred.
 */
public class RangerKMSDBCredentialPairTest {

    private static final String PROPERTY_PREFIX          = "ranger.ks.";
    private static final String KEYSTORE_PASSWORD_KEY    = "keystore.password";
    private static final String TRUSTSTORE_PASSWORD_KEY  = "truststore.password";
    private static final String CREDENTIAL_FILE_PROPERTY = ".credential.file";
    private static final String ALIAS_PROPERTY           = ".alias";

    private static final String KEYSTORE_ALIAS   = "kms.ssl.keystore.password";
    private static final String TRUSTSTORE_ALIAS = "kms.ssl.truststore.password";

    private static final String RAW_KEYSTORE_PASSWORD   = "raw-keystore-secret";
    private static final String RAW_TRUSTSTORE_PASSWORD = "raw-truststore-secret";
    private static final String STORED_KEYSTORE_PASSWORD   = "stored-keystore-secret";
    private static final String STORED_TRUSTSTORE_PASSWORD = "stored-truststore-secret";

    @TempDir
    static Path tempDir;

    private static String storeUrl;

    @BeforeAll
    public static void setUpClass() throws Exception {
        storeUrl = "localjceks://file/" + tempDir.resolve("ranger-kms-db-ssl-test.jceks").toAbsolutePath();

        Configuration hadoopConf = new Configuration();
        hadoopConf.set(CredentialProviderFactory.CREDENTIAL_PROVIDER_PATH, storeUrl);

        CredentialProvider provider = CredentialProviderFactory.getProviders(hadoopConf).get(0);
        provider.createCredentialEntry(KEYSTORE_ALIAS, STORED_KEYSTORE_PASSWORD.toCharArray());
        provider.createCredentialEntry(TRUSTSTORE_ALIAS, STORED_TRUSTSTORE_PASSWORD.toCharArray());
        provider.flush();
    }

    @Test
    public void fullPairYieldsStoredPasswordForBothPrefixes() {
        Configuration conf = createConf();
        conf.set(PROPERTY_PREFIX + KEYSTORE_PASSWORD_KEY + CREDENTIAL_FILE_PROPERTY, storeUrl);
        conf.set(PROPERTY_PREFIX + KEYSTORE_PASSWORD_KEY + ALIAS_PROPERTY, KEYSTORE_ALIAS);
        conf.set(PROPERTY_PREFIX + TRUSTSTORE_PASSWORD_KEY + CREDENTIAL_FILE_PROPERTY, storeUrl);
        conf.set(PROPERTY_PREFIX + TRUSTSTORE_PASSWORD_KEY + ALIAS_PROPERTY, TRUSTSTORE_ALIAS);

        org.junit.jupiter.api.Assertions.assertEquals(STORED_KEYSTORE_PASSWORD, RangerKMSDB.resolveSslPassword(conf, KEYSTORE_PASSWORD_KEY, PROPERTY_PREFIX));
        org.junit.jupiter.api.Assertions.assertEquals(STORED_TRUSTSTORE_PASSWORD, RangerKMSDB.resolveSslPassword(conf, TRUSTSTORE_PASSWORD_KEY, PROPERTY_PREFIX));
    }

    @Test
    public void noPairReturnsRawPasswordForBothPrefixes() {
        Configuration conf = createConf();

        org.junit.jupiter.api.Assertions.assertEquals(RAW_KEYSTORE_PASSWORD, RangerKMSDB.resolveSslPassword(conf, KEYSTORE_PASSWORD_KEY, PROPERTY_PREFIX));
        org.junit.jupiter.api.Assertions.assertEquals(RAW_TRUSTSTORE_PASSWORD, RangerKMSDB.resolveSslPassword(conf, TRUSTSTORE_PASSWORD_KEY, PROPERTY_PREFIX));
    }

    private static Configuration createConf() {
        Configuration conf = new Configuration();

        conf.set(PROPERTY_PREFIX + KEYSTORE_PASSWORD_KEY, RAW_KEYSTORE_PASSWORD);
        conf.set(PROPERTY_PREFIX + TRUSTSTORE_PASSWORD_KEY, RAW_TRUSTSTORE_PASSWORD);

        return conf;
    }

}
