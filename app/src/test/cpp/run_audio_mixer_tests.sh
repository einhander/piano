#!/bin/sh
# Host tests for the three-level instrument mixer (AudioMixer + AudioMixerBus).
# Run from the repo root (or anywhere): sh app/src/test/cpp/run_audio_mixer_tests.sh
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")/../../.." && pwd)
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
${CXX:-c++} -std=c++17 -Wall -Wextra -Werror -fsanitize=address,undefined -fno-omit-frame-pointer -I"$root/src/main/cpp" \
  "$root/src/test/cpp/audio_mixer_test.cpp" \
  "$root/src/main/cpp/engine/AudioMixer.cpp" -o "$out/audio_mixer_test"
${CXX:-c++} -std=c++17 -Wall -Wextra -Werror -fsanitize=address,undefined -fno-omit-frame-pointer -I"$root/src/main/cpp" \
  "$root/src/test/cpp/audio_mixer_bus_test.cpp" \
  "$root/src/main/cpp/engine/AudioMixerBus.cpp" \
  "$root/src/main/cpp/engine/AudioMixer.cpp" -o "$out/audio_mixer_bus_test"
"$out/audio_mixer_test"
"$out/audio_mixer_bus_test"
echo "audio mixer host tests: OK"
