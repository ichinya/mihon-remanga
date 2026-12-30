#!/usr/bin/env bash
set -euo pipefail

cd "$(mktemp -d "$RUNNER_TEMP/remanga-protoc.XXXXXXXX")"
curl --fail --silent --show-error --location --retry 3 -o protoc.zip \
  https://github.com/protocolbuffers/protobuf/releases/download/v37.1/protoc-37.1-linux-x86_64.zip
echo '46f17ec11a31c78aee697c1e588924b8a3c85d72ffbd10690f6b617a331e4bd8  protoc.zip' | sha256sum --check
unzip -q protoc.zip bin/protoc
echo "$PWD/bin" >> "$GITHUB_PATH"
