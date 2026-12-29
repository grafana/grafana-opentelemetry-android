#!/usr/bin/env bash
set -euo pipefail

[[ "${GITHUB_REPOSITORY:-}" == "grafana/grafana-opentelemetry-android" ]] || { echo 'Unexpected repository'; exit 1; }
[[ "${MAVEN_CENTRAL_ENABLED:-}" == true ]] || { echo 'Maven Central upload has not been enabled'; exit 1; }
# Read through EOF. A successful read found a NUL, which command substitution would discard.
version=
if IFS= read -r -d '' version < version.txt; then
    echo 'Invalid release version: NUL in version.txt'
    exit 1
fi
version=${version%$'\n'}
version=${version%$'\r'}
number='(0|[1-9][0-9]*)'
release_version="^${number}[.]${number}[.]${number}(-beta[.][1-9][0-9]*)?$"
[[ "$version" =~ $release_version ]] || { echo 'Invalid release version: expected X.Y.Z or X.Y.Z-beta.N (N starts at 1)'; exit 1; }
[[ "${GITHUB_REF:-}" == "refs/tags/v${version}" ]] || { echo 'Select the tag matching version.txt'; exit 1; }
[[ "$(git rev-parse HEAD)" == "${GITHUB_SHA:-}" ]] || { echo 'Checkout does not match workflow commit'; exit 1; }
[[ "$(git rev-parse "${GITHUB_REF}^{commit}")" == "$GITHUB_SHA" ]] || { echo 'Release tag changed'; exit 1; }
git merge-base --is-ancestor HEAD origin/main || { echo 'Release commit is not on main'; exit 1; }
