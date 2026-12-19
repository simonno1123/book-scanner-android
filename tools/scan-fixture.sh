#!/usr/bin/env bash
set -eu
cd "$(dirname "$0")/.."
mkdir -p app/src/androidTest/assets
file=app/src/androidTest/assets/spread.gray
curl --retry 3 -fsSL https://raw.githubusercontent.com/tvpsoft/book-ml/3f03a4c63034d6fdf6543847c7f7674c9bd9dfdc/examples/flutter/test/fixtures/spread.gray -o "$file"
test "$(git hash-object "$file")" = 2533883d4497d51cb5aeba1f8e54b7a3e8f46af3
test "$(git hash-object app/src/main/assets/book_spread.tflite)" = 1feb3c63756c8c5b34a90728bf7f3f2eb18d4b01
