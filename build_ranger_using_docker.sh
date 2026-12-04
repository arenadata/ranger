#!/bin/bash
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License

# Run from the Ranger checkout. Pass -build_image first to rebuild the local image.
# Example: ./build_ranger_using_docker.sh -build_image mvn clean verify

set -e
image_name=ranger_dev
build_jdk=${RANGER_BUILD_JAVA_VERSION:-25}
build_image=0
if [[ ${1:-} == -build_image ]]; then
    build_image=1
    shift
fi
if [[ $# == 0 ]]; then
    set -- mvn -Pall -DskipTests=true clean install
fi

if [[ ! -d security-admin ]]; then
    echo "Run this script from the Ranger checkout." >&2
    exit 1
fi

cached_jdk=$(docker image inspect --format '{{ index .Config.Labels "org.apache.ranger.build-jdk" }}' "$image_name" 2>/dev/null || true)
if [[ $build_image == 1 || $cached_jdk != "$build_jdk" ]]; then
    docker build --target standalone-builder --build-arg "RANGER_BUILD_JAVA_VERSION=$build_jdk" \
        -f dev-support/ranger-docker/Dockerfile.ranger-build -t "$image_name" dev-support/ranger-docker
fi

mkdir -p "$HOME/.m2"
docker run --rm --name ranger_build -v "$PWD:/ranger" -w /ranger -v "$HOME/.m2:/.m2" \
    --entrypoint /bin/bash "$image_name" -c '
        if [[ $1 == mvn ]]; then
            uid=$(stat -c %u pom.xml)
            if [[ $uid != 0 ]]; then
                usermod --non-unique -u "$uid" builder || exit 1
                export HOME=/home/builder
                export MAVEN_OPTS="$MAVEN_OPTS -Duser.home=$HOME"
                exec gosu builder "$@"
            fi
            export MAVEN_OPTS="$MAVEN_OPTS -Duser.home=/"
        fi
        exec "$@"
    ' -- "$@"
