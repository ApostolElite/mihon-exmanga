#!/usr/bin/env bash
# Run in the patched upstream checkout.
set -euo pipefail
version=${1:?expected upstream version}
number=${2:?expected build number}
project=https://github.com/ApostolElite/mihon-exmanga
defines=(
  "KUCHIE_FORK_VERSION=$version+$number"
  "KUCHIE_PROJECT_URL=$project"
  "KUCHIE_RELEASES_URL=$project/releases/latest"
  "KUCHIE_RELEASE_API_URL=https://api.github.com/repos/ApostolElite/mihon-exmanga/releases/latest"
)
dart_args=()
flutter_args=()
for value in "${defines[@]}"; do
  dart_args+=("-D$value")
  flutter_args+=("--dart-define=$value")
done
cp "$(dirname "$0")/check_updates.dart" tool/check_updates.dart
dart "${dart_args[@]}" tool/check_updates.dart
flutter build ios --release --no-codesign --build-name="$version" --build-number="$number" "${flutter_args[@]}"
plist=build/ios/iphoneos/Runner.app/Info.plist
test "$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$plist")" = "$version"
test "$(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' "$plist")" = "$number"
