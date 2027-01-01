#!/usr/bin/env bash
# Archive and export the signed iOS or tvOS IPA for TestFlight upload.
# Usage: bash apple/scripts/archive-and-export.sh <ios|tvos>
set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "Usage: $0 <ios|tvos>" >&2
  exit 2
fi

platform="$1"
: "${APPLE_TEAM_ID:?Missing APPLE_TEAM_ID}"
: "${ASC_KEY_ID:?Missing ASC_KEY_ID}"
: "${ASC_ISSUER_ID:?Missing ASC_ISSUER_ID}"

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "${script_dir}/.."
mkdir -p build

profiles_dir="$HOME/Library/MobileDevice/Provisioning Profiles"

case "$platform" in
  ios)
    platform_label="iOS"
    scheme="Dialbird-iOS"
    destination="generic/platform=iOS"
    archive_path="build/Dialbird-iOS.xcarchive"
    derived_data="build/derived-ios"
    export_path="build/export-ios"
    export_plist="build/ExportOptions-iOS.plist"
    profile_file="$profiles_dir/Dialbird_iOS.mobileprovision"
    multicast_entitlements="Dialbird/Dialbird.entitlements"
    no_multicast_entitlements="Dialbird/Dialbird-NoMulticast.entitlements"
    ;;
  tvos)
    platform_label="tvOS"
    scheme="Dialbird-tvOS"
    destination="generic/platform=tvOS"
    archive_path="build/Dialbird-tvOS.xcarchive"
    derived_data="build/derived-tvos"
    export_path="build/export-tvos"
    export_plist="build/ExportOptions-tvOS.plist"
    profile_file="$profiles_dir/Dialbird_tvOS.mobileprovision"
    multicast_entitlements="Dialbird/DialbirdTV.entitlements"
    no_multicast_entitlements="Dialbird/DialbirdTV-NoMulticast.entitlements"
    ;;
  *)
    echo "Unsupported platform '$platform' (expected ios or tvos)" >&2
    exit 2
    ;;
esac

profile_plist="$(security cms -D -i "$profile_file")"
profile_name="$(/usr/libexec/PlistBuddy -c "Print :Name" /dev/stdin <<< "$profile_plist")"
has_multicast="$(/usr/libexec/PlistBuddy -c "Print :Entitlements:com.apple.developer.networking.multicast" /dev/stdin <<< "$profile_plist" 2>/dev/null | tr '[:upper:]' '[:lower:]' || echo "false")"

if [[ "$has_multicast" == "true" || "$has_multicast" == "yes" ]]; then
  entitlements="$multicast_entitlements"
else
  entitlements="$no_multicast_entitlements"
  echo "::warning::${platform_label} provisioning profile '$profile_name' lacks com.apple.developer.networking.multicast; signing with $entitlements. Raw UDP LAN discovery on physical ${platform_label} devices requires Apple multicast approval."
fi

topshelf_profile_name=""
if [[ "$platform" == "tvos" ]]; then
  topshelf_profile_name="$(/usr/libexec/PlistBuddy -c "Print :Name" /dev/stdin <<< "$(security cms -D -i "$profiles_dir/Dialbird_TopShelf.mobileprovision")")"
fi

python3 - "$export_plist" "$APPLE_TEAM_ID" "$profile_name" "$topshelf_profile_name" <<'PY'
import plistlib, sys

export_plist, team_id, profile_name, topshelf_prof = sys.argv[1:5]
profiles = {"com.dialbird.app": profile_name}
if topshelf_prof:
    profiles["com.dialbird.app.TopShelfExtension"] = topshelf_prof
options = {
    "method": "app-store-connect",
    "teamID": team_id,
    "signingStyle": "manual",
    "provisioningProfiles": profiles,
    "destination": "export",
}
with open(export_plist, "wb") as f:
    plistlib.dump(options, f)
PY

if [[ "$platform" == "ios" ]]; then
  archive_extra_args=(
    "DIALBIRD_IOS_PROFILE=$profile_name"
    "DIALBIRD_IOS_ENTITLEMENTS=$entitlements"
  )
else
  archive_extra_args=(
    "DIALBIRD_TVOS_PROFILE=$profile_name"
    "DIALBIRD_TOPSHELF_PROFILE=$topshelf_profile_name"
    "DIALBIRD_TVOS_ENTITLEMENTS=$entitlements"
  )
fi

xcodebuild archive \
  -project Dialbird.xcodeproj \
  -scheme "$scheme" \
  -configuration Release \
  -destination "$destination" \
  -archivePath "$archive_path" \
  -derivedDataPath "$derived_data" \
  -clonedSourcePackagesDirPath build/SourcePackages \
  DEVELOPMENT_TEAM="$APPLE_TEAM_ID" \
  CODE_SIGN_STYLE=Manual \
  CODE_SIGN_IDENTITY="Apple Distribution" \
  LD_GENERATE_MAP_FILE=YES \
  "${archive_extra_args[@]}"

xcodebuild -exportArchive \
  -archivePath "$archive_path" \
  -exportPath "$export_path" \
  -exportOptionsPlist "$export_plist" \
  -authenticationKeyPath "$HOME/.appstoreconnect/private_keys/AuthKey_${ASC_KEY_ID}.p8" \
  -authenticationKeyID "$ASC_KEY_ID" \
  -authenticationKeyIssuerID "$ASC_ISSUER_ID"
