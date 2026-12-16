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

package org.apache.ranger.plugin.policyengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import javax.script.ScriptEngine;
import org.apache.ranger.plugin.util.GraalScriptEngineCreator;
import org.apache.ranger.plugin.util.JavaScriptEngineCreator;
import org.junit.jupiter.api.Test;

/**
 * RES._ownerUser of the JSON context is read from the resource only when a script reads it, with each script engine.
 */
public class RangerRequestScriptEvaluatorOwnerTest {
	@Test
	public void testOwnerIsNotReadIfScriptDoesNotReadIt() {
		forEachEngine(engine -> {
			CountingOwnerResource resource = new CountingOwnerResource("bob");

			assertEquals(Boolean.TRUE, evaluate(engine, resource, true, "_ctx.request.user == 'alice' && RES.table == 't1'"));
			assertEquals(0, resource.ownerReads);
		});
	}

	@Test
	public void testOwnerByFieldName() {
		forEachEngine(engine -> {
			assertEquals("bob", evaluate(engine, new CountingOwnerResource("bob"), true, "RES._ownerUser"));
			assertEquals("bob", evaluate(engine, new CountingOwnerResource("bob"), true, "_ctx.request.resource._ownerUser"));
		});
	}

	@Test
	public void testOwnerByComputedFieldName() {
		forEachEngine(engine -> {
			assertEquals("bob", evaluate(engine, new CountingOwnerResource("bob"), true, "RES['_owner' + 'User']"));
		});
	}

	@Test
	public void testOwnerInStringifiedResource() {
		forEachEngine(engine -> {
			assertEquals(Boolean.TRUE, evaluate(engine, new CountingOwnerResource("bob"), true, "J(RES).indexOf('\"_ownerUser\":\"bob\"') >= 0"));
		});
	}

	@Test
	public void testOwnerInResourceKeys() {
		forEachEngine(engine -> {
			assertEquals(Boolean.TRUE, evaluate(engine, new CountingOwnerResource("bob"), true, "Object.keys(RES).indexOf('_ownerUser') >= 0"));
		});
	}

	@Test
	public void testOwnerIsReadOnce() {
		forEachEngine(engine -> {
			CountingOwnerResource resource = new CountingOwnerResource("bob");

			assertEquals(Boolean.TRUE, evaluate(engine, resource, true, "RES._ownerUser == 'bob' && RES._ownerUser != 'carol' && ctx.getResourceOwnerUser() == 'bob'"));
			assertEquals(1, resource.ownerReads);
		});
	}

	@Test
	public void testResourceWithoutOwner() {
		forEachEngine(engine -> {
			CountingOwnerResource resource = new CountingOwnerResource(null);

			assertEquals(Boolean.TRUE, evaluate(engine, resource, true, "RES._ownerUser === null && RES._ownerUser === null"));
			assertEquals(1, resource.ownerReads);
		});
	}

	@Test
	public void testResourceWithoutValues() {
		forEachEngine(engine -> {
			assertEquals("bob", evaluate(engine, new RangerAccessResourceImpl() {
				@Override
				public String getOwnerUser() {
					return "bob";
				}
			}, true, "RES._ownerUser"));
		});
	}

	@Test
	public void testResourceValueNamedLikeOwnerField() {
		forEachEngine(engine -> {
			CountingOwnerResource resource = new CountingOwnerResource("bob");
			resource.setValue("_ownerUser", "mallory");

			assertEquals("bob", evaluate(engine, resource, true, "RES._ownerUser"));
		});
	}

	@Test
	public void testOwnerWithoutJsonContext() {
		forEachEngine(engine -> {
			CountingOwnerResource resource = new CountingOwnerResource("bob");

			assertEquals("bob", evaluate(engine, resource, false, "ctx.getResourceOwnerUser()"));
			assertEquals(1, resource.ownerReads);
		});
	}

	private static Object evaluate(ScriptEngine scriptEngine, RangerAccessResourceImpl resource, boolean enableJsonCtx, String script) {
		RangerAccessRequest request = new RangerAccessRequestImpl(resource, "select", "alice", Collections.emptySet(), Collections.emptySet());

		return new RangerRequestScriptEvaluator(request, scriptEngine, enableJsonCtx).evaluateScript(script);
	}

	/**
	 * Runs the test with GraalJS and, in the JDKs before 15, with Nashorn: in the newer JDKs the engine named
	 * JavaScript is GraalJS without host access.
	 */
	private static void forEachEngine(Consumer<ScriptEngine> test) {
		List<ScriptEngine> engines = new ArrayList<>();
		ScriptEngine       graal   = new GraalScriptEngineCreator().getScriptEngine(null);
		ScriptEngine       nashorn = new JavaScriptEngineCreator().getScriptEngine(null);

		assertNotNull(graal, "GraalJS is not available");
		engines.add(graal);

		if (nashorn != null && nashorn.getFactory().getEngineName().contains("Nashorn")) {
			engines.add(nashorn);
		}

		for (ScriptEngine engine : engines) {
			test.accept(engine);
		}
	}

	private static final class CountingOwnerResource extends RangerAccessResourceImpl {
		private final String owner;
		private int ownerReads;

		private CountingOwnerResource(String owner) {
			this.owner = owner;
			setValue("table", "t1");
		}

		@Override
		public String getOwnerUser() {
			ownerReads++;
			return owner;
		}
	}
}
