#!/usr/bin/env bash
set -euo pipefail

if (( $# != 1 )); then
  printf 'Usage: bash %s /path/to/jetbrains-ide\n' "$0" >&2
  exit 2
fi

ide="$(cd -- "$1" && pwd -P)"
plugin="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
repo="$(cd -- "$plugin/.." && pwd -P)"
javac="${CODEX_ACP_JAVAC:-$ide/jbr/bin/javac}"
if [[ ! -x $javac ]]; then
  printf 'The build needs javac 21. Set CODEX_ACP_JAVAC if the IDE does not bundle it.\n' >&2
  exit 1
fi

sources="$plugin/src/main/java/io/github/prapeller/codexacp"

build="$plugin/build"
mkdir -p -- "$build"
stage="$(mktemp -d "$build/.build.XXXXXXXX")"
trap 'rm -rf -- "$stage"' EXIT

name=jetbrains-codex-acp-plugin
classes="$stage/classes"
distribution="$stage/distribution"
mkdir -p -- "$classes/META-INF" "$classes/codex-runtime" "$distribution/$name/lib"
media_dir="${CODEX_ACP_MEDIA_DIR:-}"
if [[ -n $media_dir ]]; then
  if [[ ! -d $media_dir ]]; then
    printf 'Video tool bundle directory does not exist: %s\n' "$media_dir" >&2
    exit 1
  fi
  for platform in "$media_dir"/*; do
    [[ -d $platform ]] || continue
    case "${platform##*/}" in
      windows-x64|windows-arm64) suffix=.exe ;;
      linux-x64|linux-arm64|macos-x64|macos-arm64) suffix= ;;
      *) continue ;;
    esac
    if [[ ! -f $platform/ffmpeg$suffix || ! -f $platform/ffprobe$suffix || ! -f $platform/LICENSE ]]; then
      printf 'Incomplete video bundle in %s (need ffmpeg, ffprobe and LICENSE)\n' "$platform" >&2
      exit 1
    fi
    media="$distribution/$name/media/${platform##*/}"
    mkdir -p -- "$media"
    cp -- "$platform/ffmpeg$suffix" "$platform/ffprobe$suffix" "$platform/LICENSE" "$media/"
    if [[ -f $platform/SOURCE ]]; then
      cp -- "$platform/SOURCE" "$media/"
    fi
    chmod +x -- "$media/ffmpeg$suffix" "$media/ffprobe$suffix"
  done
fi
classpath="$ide/lib/*:$ide/lib/modules/*:$ide/plugins/terminal/lib/*:$ide/plugins/terminal/lib/modules/*"

"$javac" --release 21 -encoding UTF-8 -proc:none -classpath "$classpath" -d "$classes" "$sources"/*.java
cp -- "$plugin/src/main/resources/META-INF/"*.xml "$classes/META-INF/"
cp -- "$repo/LICENSE" "$classes/META-INF/LICENSE"
cp -- "$repo/codex-acp.mjs" "$repo/package.json" "$repo/npm-shrinkwrap.json" "$classes/codex-runtime/"

(cd -- "$classes" && zip -qr "$distribution/$name/lib/$name.jar" .)
(cd -- "$distribution" && zip -qr "$stage/$name.zip" "$name")
mv -- "$stage/$name.zip" "$build/$name.zip"
printf '%s\n' "$build/$name.zip"
