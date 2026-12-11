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

package org.apache.ranger.plugin.conditionevaluator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;

import org.apache.ranger.plugin.model.RangerPolicy.RangerPolicyItemCondition;
import org.apache.ranger.plugin.model.RangerServiceDef.RangerPolicyConditionDef;
import org.apache.ranger.plugin.policyengine.RangerAccessRequest;
import org.apache.ranger.plugin.policyengine.RangerAccessRequestImpl;
import org.apache.ranger.plugin.policyengine.RangerAccessResourceImpl;
import org.apache.ranger.plugin.policyengine.RangerRequestScriptEvaluator;
import org.apache.ranger.plugin.util.RangerAccessRequestUtil;
import org.apache.ranger.plugin.util.ScriptEngineUtil;
import org.junit.Test;

/**
 * The owner token of the request context is read only when used, and resolves to the owner name for the scripts and
 * the context attribute conditions.
 */
public class RangerOwnerTokenConditionTest {
	private static final String OWNER_TOKEN = RangerAccessRequestUtil.KEY_TOKEN_NAMESPACE + RangerAccessRequestUtil.KEY_OWNER;

	@Test
	public void testScriptReadsOwnerName() {
		RangerRequestScriptEvaluator evaluator = new RangerRequestScriptEvaluator(createRequest("alice"), ScriptEngineUtil.createScriptEngine(null), false);

		assertEquals("alice", evaluator.evaluateScript("ctx.getRequestContextAttribute('" + OWNER_TOKEN + "')"));
	}

	@Test
	public void testInConditionMatchesOwnerName() {
		RangerConditionEvaluator condition = createCondition(new RangerContextAttributeValueInCondition(), "alice", "bob");

		assertTrue(condition.isMatched(createRequest("alice")));
		assertFalse(condition.isMatched(createRequest("carol")));
	}

	@Test
	public void testNotInConditionMatchesOwnerName() {
		RangerConditionEvaluator condition = createCondition(new RangerContextAttributeValueNotInCondition(), "bob");

		assertTrue(condition.isMatched(createRequest("alice")));
		assertFalse(condition.isMatched(createRequest("bob")));
	}

	/**
	 * Initializes a context attribute condition on the owner token with the given owners.
	 */
	private static RangerConditionEvaluator createCondition(RangerAbstractConditionEvaluator condition, String... owners) {
		RangerPolicyConditionDef conditionDef = new RangerPolicyConditionDef();
		conditionDef.setName("owner");
		conditionDef.setEvaluatorOptions(Collections.singletonMap("attributeName", OWNER_TOKEN));

		condition.setConditionDef(conditionDef);
		condition.setPolicyItemCondition(new RangerPolicyItemCondition("owner", Arrays.asList(owners)));
		condition.init();

		return condition;
	}

	/**
	 * Creates a request on a resource of the given owner, with the owner token in the context as the policy engine sets it.
	 */
	private static RangerAccessRequest createRequest(String owner) {
		RangerAccessResourceImpl resource = new RangerAccessResourceImpl();
		resource.setOwnerUser(owner);

		RangerAccessRequestImpl request = new RangerAccessRequestImpl(resource, "select", "user1", Collections.emptySet(), Collections.emptySet());
		RangerAccessRequestUtil.setOwnerInContext(request.getContext(), resource);

		return request;
	}
}
