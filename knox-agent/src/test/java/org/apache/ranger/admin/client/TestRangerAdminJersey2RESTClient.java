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

package org.apache.ranger.admin.client;

import org.apache.hadoop.conf.Configuration;
import org.junit.Test;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class TestRangerAdminJersey2RESTClient {
    @Test
    public void testMissingAdminUrlNamesKnoxProperty() {
        String prefix = "ranger.plugin.knox";
        String key = prefix + ".policy.rest.url";
        Configuration config = new Configuration(false);

        for (String value : new String[] {"", "  ", " , , "}) {
            config.set(key, value);
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () ->
                    new RangerAdminJersey2RESTClient().init("knox_test", "knox", prefix, config));

            assertTrue(error.getMessage(), error.getMessage().contains(key));
        }
    }
}
