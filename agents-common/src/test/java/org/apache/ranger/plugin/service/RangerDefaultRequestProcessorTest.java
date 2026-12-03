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

package org.apache.ranger.plugin.service;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;

import java.util.Collections;

import org.apache.ranger.plugin.policyengine.PolicyEngine;
import org.apache.ranger.plugin.policyengine.RangerAccessRequestImpl;
import org.apache.ranger.plugin.policyengine.RangerAccessResourceImpl;
import org.apache.ranger.plugin.util.RangerAccessRequestUtil;
import org.apache.ranger.plugin.util.StringTokenReplacer;
import org.junit.Test;

/**
 * Checks the owner token that {@link RangerDefaultRequestProcessor} stores in the request context.
 */
public class RangerDefaultRequestProcessorTest {
	private static final StringTokenReplacer TOKEN_REPLACER = new StringTokenReplacer('{', '}', '\\', "");

	@Test
	public void testOwnerSetByPluginIsKeptIfResourceHasNoOwner() {
		assertEquals("/home/alice", preProcessWithOwnerSetByPlugin(new RangerAccessResourceImpl()));
	}

	@Test
	public void testResourceOwnerReplacesOwnerSetByPlugin() {
		RangerAccessResourceImpl resource = new RangerAccessResourceImpl();
		resource.setOwnerUser("bob");

		assertEquals("/home/bob", preProcessWithOwnerSetByPlugin(resource));
	}

	/**
	 * Preprocesses a request whose context already has the owner "alice", as a plugin may set it, and returns the
	 * resource value "/home/{OWNER}" with the owner token replaced.
	 */
	private static String preProcessWithOwnerSetByPlugin(RangerAccessResourceImpl resource) {
		RangerAccessRequestImpl request = new RangerAccessRequestImpl(resource, "read", "user1", Collections.emptySet(), Collections.emptySet());
		RangerAccessRequestUtil.setOwnerInContext(request.getContext(), "alice");

		new RangerDefaultRequestProcessor(mock(PolicyEngine.class)).preProcess(request);

		return TOKEN_REPLACER.replaceTokens("/home/{OWNER}", request.getContext());
	}
}
