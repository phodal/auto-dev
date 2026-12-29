#!/bin/sh
# Keep one Gradle build and toolchain for every repository entry point.
APP_HOME=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P) || exit 1
exec "$APP_HOME/autodev4/gradlew" --project-dir "$APP_HOME/autodev4" "$@"
