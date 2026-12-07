#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck source=prepare_bundled_katago.sh
source "$ROOT_DIR/scripts/prepare_bundled_katago.sh"

[[ "$KATAGO_TAG" == "v1.18.2" ]]
[[ "$(catalog_get katagoSourceCommit)" == "47aadc08518b3e121f22539796c911002f699584" ]]
[[ "$KATAGO_RELEASE_BASE" == "https://github.com/wimi321/lizzieyzy-next/releases/download/"* ]]
[[ "$PREFERRED_MODEL_NAME" == "kata1-tf3-b11c768-s12382M-d6533M.bin.gz" ]]
[[ "$PREFERRED_MODEL_SIZE_BYTES" == "262041254" ]]
[[ "$MODEL_URL" == "https://media.katagotraining.org/uploaded/networks/models/kata1/$PREFERRED_MODEL_NAME" ]]
[[ "$PREFERRED_MODEL_SHA256" == \
  "956c98c653825131233ca63ffe39f2a2270db957faf8650cddc8a60165b438a1" ]]
[[ "$HUMAN_SL_CUDA_COMPANION_SHA256" == \
  "$(catalog_get assets.windows-nvidia.executableSha256)" ]]
for pair in "windows-cpu|$WINDOWS_ASSET" "windows-opencl|$WINDOWS_OPENCL_ASSET" \
  "windows-nvidia|$WINDOWS_NVIDIA_ASSET" "linux-cpu|$LINUX_ASSET" \
  "linux-opencl|$LINUX_OPENCL_ASSET" "linux-nvidia|$LINUX_NVIDIA_ASSET"; do
  id="${pair%%|*}"
  asset="${pair#*|}"
  [[ "$asset" == "$(catalog_get "assets.$id.assetName")" ]]
  sha="$(expected_asset_sha256 "$asset")"
  [[ "$sha" =~ ^[0-9a-f]{64}$ ]]
  [[ "$sha" == "$(catalog_get "assets.$id.sha256")" ]]
done

uname() {
  printf '%s\n' "MINGW64_NT-10.0"
}

if is_macos_host; then
  echo "Windows Git Bash must not be detected as macOS" >&2
  exit 1
fi

skip_output="$(prepare_macos_bundle)"
grep -Fq "Skipping macOS KataGo bundle on non-macOS host" <<<"$skip_output"

uname() {
  printf '%s\n' "Linux"
}

if is_macos_host; then
  echo "Linux must not be detected as macOS" >&2
  exit 1
fi

uname() {
  printf '%s\n' "Darwin"
}

if ! is_macos_host; then
  echo "Darwin must be detected as macOS" >&2
  exit 1
fi

mac_machine="arm64"
uname() {
  if [[ "${1:-}" == "-m" ]]; then
    printf '%s\n' "$mac_machine"
  else
    printf '%s\n' "Darwin"
  fi
}

[[ "$(detect_macos_platform_dir)" == "macos-arm64" ]]

# Intel Macs, including a Rosetta shell, are told why before any engine download starts.
mac_machine="x86_64"
if intel_output="$(detect_macos_platform_dir 2>&1)"; then
  echo "Intel Macs must not resolve a KataGo engine target: $intel_output" >&2
  exit 1
fi
grep -Fq "does not provide a KataGo engine for Intel (x86_64) Macs" <<<"$intel_output"
grep -Fq "MACOS_KATAGO_ARCH=arm64" <<<"$intel_output"
[[ "$(MACOS_KATAGO_ARCH=arm64 detect_macos_platform_dir)" == "macos-arm64" ]]

reader_log="$(mktemp)"
record_reader() {
  printf '%s\n' "$*" >>"$reader_log"
}
if (CATEGORY_READER=record_reader; prepare_source_bundle) 2>/dev/null; then
  echo "Intel source bundle preparation must fail" >&2
  exit 1
fi
if [[ -s "$reader_log" ]]; then
  echo "Intel source bundle preparation must not request engine assets" >&2
  exit 1
fi
if (prepare_macos_bundle) 2>/dev/null; then
  echo "Intel macOS bundle preparation must fail" >&2
  exit 1
fi
rm -f "$reader_log"

echo "prepare_bundled_katago host gating tests passed"
