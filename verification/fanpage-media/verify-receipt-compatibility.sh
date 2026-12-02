#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
classes=$(mktemp -d)
trap 'rm -rf "$classes"' EXIT
javac -encoding UTF-8 -d "$classes" \
  src/main/java/com/socialhub/googlesheets/service/SheetPlatformStatus.java \
  verification/fanpage-media/FanpageReceiptCompatibilityCheck.java
java -cp "$classes" com.socialhub.googlesheets.service.FanpageReceiptCompatibilityCheck
