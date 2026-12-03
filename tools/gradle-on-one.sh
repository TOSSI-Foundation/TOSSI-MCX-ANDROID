#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 TOSSI Foundation
# SPDX-License-Identifier: Apache-2.0

# The earlier name of tools/gradle-build.sh (kept so existing commands work): the build machine is tools/site.env's.
exec "$(dirname "${BASH_SOURCE[0]}")/gradle-build.sh" "$@"
