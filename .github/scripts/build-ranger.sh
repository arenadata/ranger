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

if [[ $goal == deploy ]]; then
  set -- "$@" -DdeployAtEnd=true
fi
exec mvn "$@" "$goal"
