#!/usr/bin/env bash

script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd) || exit 1

# Subshell keeps the cd local: the caller's working directory is preserved
# even when this script is sourced.
(
   cd "$script_dir" || exit 1
   exec bash "$script_dir/../buildSrc/scripts/decrypt.sh" --defaults \
      "release.keystore" \
      "debug.keystore" \
      "../app/google-services.json" \
      "Surveilance-playstore.json" \
      "keystore.properties" \
      -- "$@"
)
