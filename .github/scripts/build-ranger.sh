#!/usr/bin/env bash
# Licensed to the Apache Software Foundation (ASF) under one
# or more contributor license agreements.  See the NOTICE file
# distributed with this work for additional information
# regarding copyright ownership.  The ASF licenses this file
# to you under the Apache License, Version 2.0 (the
# "License"); you may not use this file except in compliance
# with the License.  You may obtain a copy of the License at
#
#   http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing,
# software distributed under the License is distributed on an
# "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
# KIND, either express or implied.  See the License for the
# specific language governing permissions and limitations
# under the License.

set -euo pipefail

# The audit spool tests require Maven target directories with mode 0755.
umask 022

goal=$1
shift
case "$goal" in
  install|deploy) ;;
  *) printf 'Expected Maven goal install or deploy, got %s\n' "$goal" >&2; exit 2 ;;
esac

hive_modules=hive-agent,ranger-hive-plugin-shim,resource-mapping-manager
hive_modules+=,ranger-hive-chained-plugin-base,ranger-hive-chained-plugin-hdfs,ranger-hive-chained-plugin-ozone
hive_modules+=,ranger-hive-chained-plugin-starrocks,ranger-hive-chained-plugin-trino
core_exclusions="!${hive_modules//,/,!},!plugin-trino,!distro"

# Install each stage's artifacts in the same Maven repository for downstream modules.
# Keep the default reactor profiles, including native modules enabled on this runner.
JAVA_HOME="$JAVA_HOME_11_X64" PATH="$JAVA_HOME_11_X64/bin:$PATH" \
  mvn "$@" -pl "$core_exclusions" "$goal"

JAVA_HOME="$JAVA_HOME_21_X64" PATH="$JAVA_HOME_21_X64/bin:$PATH" \
  mvn "$@" -pl "$hive_modules" "$goal"

# Trino SPI uses Java 25 bytecode, which requires a newer SpotBugs than Ranger's default.
JAVA_HOME="$JAVA_HOME_25_X64" PATH="$JAVA_HOME_25_X64/bin:$PATH" \
  mvn "$@" -pl plugin-trino -Dspotbugs.plugin.version=4.9.8.3 "$goal"

JAVA_HOME="$JAVA_HOME_21_X64" PATH="$JAVA_HOME_21_X64/bin:$PATH" \
  mvn "$@" -pl distro "$goal"
