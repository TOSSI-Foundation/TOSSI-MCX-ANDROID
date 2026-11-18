#!/usr/bin/env bash
# The earlier name of tools/gradle-build.sh (kept so existing commands work): the build machine is tools/site.env's.
exec "$(dirname "${BASH_SOURCE[0]}")/gradle-build.sh" "$@"
