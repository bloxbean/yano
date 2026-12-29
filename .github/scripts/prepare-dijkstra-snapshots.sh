#!/usr/bin/env bash
# ADR-066. Build only the unreleased revisions in the catalog. No remote publication.
set -euo pipefail
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
catalog=gradle/libs.versions.toml
checkout() {
    local repo=$1 sha=$2
    git init -q "$work/$repo"
    git -C "$work/$repo" fetch -q --depth 1 "https://github.com/bloxbean/$repo.git" "$sha"
    git -C "$work/$repo" checkout -q --detach "$sha"
}

yaci=a1148cc7e3b778eb45bfb5051d8a9822124bf488
julc=76b2f170c140d3a3f6640572a4918cc44053c658
yaci_version="0.5.0-pre18-${yaci:0:7}-SNAPSHOT"
julc_version="0.1.0-pre23-${julc:0:7}-SNAPSHOT"

# The catalog also controls snapshot setup for pushes and stacked pull requests.
if ! grep -Fq -e "\"$yaci_version\"" -e "\"$julc_version\"" "$catalog"; then exit 0; fi
echo "ORG_GRADLE_PROJECT_useMavenLocal=true" >> "$GITHUB_ENV"

if grep -Fq "\"$yaci_version\"" "$catalog"; then
    checkout yaci "$yaci"
    (cd "$work/yaci" && ./gradlew -PskipSigning=true publishToMavenLocal)
    echo "ORG_GRADLE_PROJECT_localYaciVersion=$yaci_version" >> "$GITHUB_ENV"
fi
if grep -Fq "\"$julc_version\"" "$catalog"; then
    checkout julc "$julc"
    (cd "$work/julc" && ./gradlew -PskipSigning=true -Pversion=0.1.0-pre23-SNAPSHOT \
        -PcardanoClientLibVersion=0.8.0-pre9 \
        :julc-core:publishToMavenLocal :julc-vm:publishToMavenLocal :julc-bls:publishToMavenLocal \
        :julc-ledger-api:publishToMavenLocal :julc-compiler:publishToMavenLocal \
        :julc-stdlib:publishToMavenLocal :julc-vm-java:publishToMavenLocal \
        :julc-cardano-client-lib:publishToMavenLocal)
    echo "ORG_GRADLE_PROJECT_localJulcVersion=$julc_version" >> "$GITHUB_ENV"
fi
