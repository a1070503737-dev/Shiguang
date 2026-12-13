#!/usr/bin/env bash
# Optional independent developer checks after testDebugUnitTest. The app has no such dependency.
set -euo pipefail
cd "$(dirname "$0")"/../app
out=build/verification
for f in testMP.jpg extracted.jpg exif.jpg avifMP.avif split.avif restored.mp4 tags.mp4 extracted.mp4 avif.mp4; do
    ffmpeg -v error -xerror -i "$out/$f" -f null -
    echo "Decoded $f"
done
cmp "$out/extracted.mp4" src/test/resources/sample.mp4
cmp "$out/avif.mp4" src/test/resources/sample.mp4
cmp "$out/split.avif" src/test/resources/sample.avif
ffprobe -v error -show_entries format_tags=creation_time -of default=nw=1 "$out/restored.mp4" | grep -F '2023-12-25T10:30:25.000000Z'
ffprobe -v error -show_entries format_tags=location -of default=nw=1 "$out/tags.mp4" | grep -F '+31.23040+121.47370+3.50/'
ffprobe -v error -show_entries format_tags=comment -of default=nw=1 "$out/tags.mp4" | grep -F '公园'
echo 'Media validation passed.'
