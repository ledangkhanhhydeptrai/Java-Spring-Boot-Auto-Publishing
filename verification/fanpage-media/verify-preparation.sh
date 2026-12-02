#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
classes=$(mktemp -d)
trap 'rm -rf "$classes"' EXIT
javac -encoding UTF-8 -d "$classes" \
  src/main/java/com/socialhub/media/service/implement/CloudinaryImageUrl.java \
  src/main/java/com/socialhub/media/drive/DriveMediaPlan.java \
  src/main/java/com/socialhub/googlesheets/controller/FanpageMediaPartPlan.java \
  src/main/java/com/socialhub/googlesheets/controller/FanpageMediaPreparationRules.java \
  verification/fanpage-media/FanpageMediaPreparationCheck.java
java -cp "$classes" com.socialhub.googlesheets.controller.FanpageMediaPreparationCheck
