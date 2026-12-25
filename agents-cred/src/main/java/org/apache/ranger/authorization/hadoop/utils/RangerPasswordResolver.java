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

package org.apache.ranger.authorization.hadoop.utils;

import org.slf4j.Logger;

/**
 * Resolves an optional password.credential.file / password.alias property pair to a password.
 * When the pair is absent, incomplete, or the credential cannot be read, the raw value of the
 * password property is returned and a warning (never containing the password itself) is logged.
 */
public final class RangerPasswordResolver {

	private RangerPasswordResolver() {
		//
	}

	/**
	 * Resolves the credential pair of a password property.
	 * <p>
	 * Reference contract: whenever the raw password is used (the pair is absent, incomplete, or
	 * the store yields no usable value), the method returns the very same reference it was given
	 * for {@code password}, and only a value read from the store is returned as a different
	 * string. Callers may therefore tell "the value came from the store" from "fell back to the
	 * raw password" with a reference comparison ({@code resolved != password}) instead of string
	 * equality.
	 *
	 * @param password the raw value of the password property, returned as is when the credential pair cannot be used
	 * @param credentialFile the URI of the Hadoop credential store (jceks://, localjceks://, env://), may be null or empty
	 * @param alias the alias of the credential in the store, may be null or empty
	 * @param propertyPrefix the prefix of the password property, used to identify the owner of an incomplete pair in warnings
	 * @param log the logger of the caller
	 * @return the credential from the store when both properties are set and the store yields a non-blank value,
	 * the raw password otherwise
	 */
	public static String resolve(String password, String credentialFile, String alias, String propertyPrefix, Logger log) {
		boolean hasCredentialFile = isNotBlank(credentialFile);
		boolean hasAlias          = isNotBlank(alias);

		if (!hasCredentialFile && !hasAlias) {
			return password;
		}

		if (!hasCredentialFile || !hasAlias) {
			log.warn("password.credential.file and password.alias are both needed for " + propertyPrefix + ", the password property is used");
			return password;
		}

		String url          = credentialFile.trim();
		String aliasTrimmed = alias.trim();

		try {
			String fromStore = RangerCredentialProvider.getInstance().getCredentialString(url, aliasTrimmed);

			if (isNotBlank(fromStore)) {
				return fromStore;
			}
		} catch (Exception exception) {
			// any store error falls back to the password property; the store already logs it
		}

		log.warn("no credential for alias " + aliasTrimmed + " in " + url + " for " + propertyPrefix + ", the password property is used");
		return password;
	}

	private static boolean isNotBlank(String value) {
		if (value == null) {
			return false;
		}

		for (int i = 0; i < value.length(); i++) {
			if (!Character.isWhitespace(value.charAt(i))) {
				return true;
			}
		}

		return false;
	}

}
