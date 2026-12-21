#!/bin/sh
# Called by the updater workflow. The CLI shares getsentry/toolkit with other products, so its tags
# look like cli@4.6.0, while the properties file holds the bare version and the SHA-256 of each
# classifier.
set -eu

script_dir=$(dirname "$0")
cd "$script_dir/.."
file='src/main/resources/sentry-cli.properties'
tag_prefix='cli@'

case "${1:-}" in
get-version)
    version=$(sed -n 's/^version = //p' "$file")
    if [ -z "$version" ]; then
        printf 'Failed to find the CLI version in %s\n' "$file" >&2
        exit 1
    fi
    printf '%s%s\n' "$tag_prefix" "$version"
    ;;
get-repo)
    printf '%s\n' 'https://github.com/getsentry/toolkit'
    ;;
set-version)
    version=${2#"$tag_prefix"}
    spec=$(curl --fail --silent --show-error --location --max-time 60 \
        "https://release-registry.services.sentry.io/apps/sentry/$version")
    # Maven Central has the same .gz files as the registry, under classifiers: sentry-darwin-arm64.gz
    # is io.sentry:sentry-cli:gz:osx-aarch_64.
    hashes=$(printf '%s' "$spec" | jq -e -r '
        [.files | to_entries[]
            | select(.key | test("^sentry-(darwin|linux|windows)-[a-z0-9-]+(\\.exe)?\\.gz$"))
            | (.key | sub("^sentry-"; "") | sub("(\\.exe)?\\.gz$"; "") | sub("^darwin-"; "osx-")
                | sub("-x64"; "-x86_64") | sub("-arm64"; "-aarch_64")) as $classifier
            | "\($classifier) = \(.value.checksums["sha256-hex"] // error("no SHA-256 for \(.key)"))"]
        | if length == 8 then .[] else error("expected 8 CLI downloads, found \(length)") end')
    {
        printf '# Sentry CLI (io.sentry:sentry-cli) that the plugin resolves, and the SHA-256 of each\n'
        printf '# classifier.\n'
        printf '# Updated by scripts/update-cli.sh.\n'
        printf 'version = %s\n' "$version"
        printf '%s\n' "$hashes"
    } >"$file"
    ;;
*)
    printf 'Unknown argument %s\n' "${1:-}" >&2
    exit 1
    ;;
esac
