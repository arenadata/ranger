/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.ranger.authorization.hadoop.utils;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.alias.CredentialProvider;
import org.apache.hadoop.security.alias.CredentialProviderFactory;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import org.slf4j.Logger;

public class RangerPasswordResolverTest {

	private static final String PROPERTY_PREFIX = "ranger.audit.elasticsearch";

	private static final String ALIAS        = "es.password";
	private static final String STORED       = "stored-secret";
	private static final String RAW          = "raw-secret";
	private static final String BLANK_STORED = " \t ";

	private static File   storeFile;
	private static String storeUrl;

	private static File   blankStoreFile;
	private static String blankStoreUrl;

	@BeforeClass
	public static void setUpClass() throws Exception {
		storeFile = File.createTempFile("ranger-test", ".jceks");
		storeUrl = "localjceks://file/" + storeFile.getAbsolutePath();
		createCredentialEntry(storeUrl, ALIAS, STORED);

		blankStoreFile = File.createTempFile("ranger-test-blank", ".jceks");
		blankStoreUrl = "localjceks://file/" + blankStoreFile.getAbsolutePath();
		createCredentialEntry(blankStoreUrl, ALIAS, BLANK_STORED);
	}

	@AfterClass
	public static void tearDownClass() {
		if (storeFile != null && storeFile.exists()) {
			storeFile.delete();
		}

		if (blankStoreFile != null && blankStoreFile.exists()) {
			blankStoreFile.delete();
		}
	}

	@Test
	public void noPairReturnsRawSilently() {
		List<String> warnings = new ArrayList<>();
		Logger       log      = createLoggerMock(warnings);

		String result = RangerPasswordResolver.resolve(RAW, null, null, PROPERTY_PREFIX, log);
		assertEquals(RAW, result);
		assertSame(RAW, result);

		assertEquals(RAW, RangerPasswordResolver.resolve(RAW, "", "", PROPERTY_PREFIX, log));

		assertTrue("Expected no warnings, got: " + warnings, warnings.isEmpty());
	}

	@Test
	public void storeWinsOverRaw() {
		List<String> warnings = new ArrayList<>();
		Logger       log      = createLoggerMock(warnings);

		assertEquals(STORED, RangerPasswordResolver.resolve(RAW, storeUrl, ALIAS, PROPERTY_PREFIX, log));

		assertTrue("Expected no warnings, got: " + warnings, warnings.isEmpty());
	}

	@Test
	public void halfPairWarnsAndFallsBack() {
		List<String> fileOnlyWarnings = new ArrayList<>();
		assertEquals(RAW, RangerPasswordResolver.resolve(RAW, storeUrl, "", PROPERTY_PREFIX, createLoggerMock(fileOnlyWarnings)));
		assertEquals("Expected exactly one warning for credential file without alias, got: " + fileOnlyWarnings, 1, fileOnlyWarnings.size());

		List<String> aliasOnlyWarnings = new ArrayList<>();
		assertEquals(RAW, RangerPasswordResolver.resolve(RAW, "", ALIAS, PROPERTY_PREFIX, createLoggerMock(aliasOnlyWarnings)));
		assertEquals("Expected exactly one warning for alias without credential file, got: " + aliasOnlyWarnings, 1, aliasOnlyWarnings.size());
	}

	@Test
	public void unknownAliasFallsBackToRaw() {
		List<String> warnings = new ArrayList<>();
		Logger       log      = createLoggerMock(warnings);

		String result = RangerPasswordResolver.resolve(RAW, storeUrl, "no.such.alias", PROPERTY_PREFIX, log);
		assertEquals(RAW, result);
		assertSame(RAW, result);

		assertEquals("Expected exactly one warning, got: " + warnings, 1, warnings.size());
		assertFalse("Warning must not contain the raw password: " + warnings.get(0), warnings.get(0).contains(RAW));
	}

	@Test
	public void storeErrorFallsBackToRaw() {
		List<String> warnings = new ArrayList<>();
		Logger       log      = createLoggerMock(warnings);

		assertEquals(RAW, RangerPasswordResolver.resolve(RAW, "localjceks://file/nonexistent.jceks", ALIAS, PROPERTY_PREFIX, log));

		assertEquals("Expected exactly one warning, got: " + warnings, 1, warnings.size());
	}

	@Test
	public void blankStoreValueFallsBackToRaw() {
		List<String> warnings = new ArrayList<>();
		Logger       log      = createLoggerMock(warnings);

		assertEquals(RAW, RangerPasswordResolver.resolve(RAW, blankStoreUrl, ALIAS, PROPERTY_PREFIX, log));

		assertEquals("Expected exactly one warning, got: " + warnings, 1, warnings.size());
	}

	@Test
	public void pairIsTrimmed() {
		List<String> warnings = new ArrayList<>();
		Logger       log      = createLoggerMock(warnings);

		assertEquals(STORED, RangerPasswordResolver.resolve(RAW, " " + storeUrl + " ", " " + ALIAS + " ", PROPERTY_PREFIX, log));

		assertTrue("Expected no warnings, got: " + warnings, warnings.isEmpty());
	}

	@Test
	public void nullRawWithNoPair() {
		assertEquals(null, RangerPasswordResolver.resolve(null, null, null, PROPERTY_PREFIX, createLoggerMock(new ArrayList<String>())));
	}

	private static void createCredentialEntry(String url, String alias, String value) throws Exception {
		Configuration hadoopConf = new Configuration();
		hadoopConf.set(CredentialProviderFactory.CREDENTIAL_PROVIDER_PATH, url);

		CredentialProvider provider = CredentialProviderFactory.getProviders(hadoopConf).get(0);
		provider.createCredentialEntry(alias, value.toCharArray());
		provider.flush();
	}

	/**
	 * Creates a slf4j {@link Logger} mock that records warn messages, so that tests can assert
	 * on the number of warnings and on their text without pulling in a mocking framework.
	 */
	private static Logger createLoggerMock(final List<String> warnings) {
		return (Logger) Proxy.newProxyInstance(RangerPasswordResolverTest.class.getClassLoader(), new Class<?>[] { Logger.class }, new InvocationHandler() {
			@Override
			public Object invoke(Object proxy, Method method, Object[] args) {
				if ("warn".equals(method.getName())) {
					warnings.add(args != null && args.length > 0 && args[0] != null ? String.valueOf(args[0]) : "");
				}
				return null;
			}
		});
	}

}
