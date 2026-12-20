#!/usr/bin/env bash
# Fetches whisper.cpp and llama.cpp at the exact commits this project was written against.
# Run once from the project root before opening in Android Studio:  ./scripts/fetch-deps.sh
set -euo pipefail

WHISPER_COMMIT=c331e9ca30b539cb5104150cabd654b6d6cd011c
LLAMA_COMMIT=3e09b6332076c062356d4fd3201247cb2d2b8d7d

cd "$(dirname "$0")/.."
mkdir -p third_party

fetch() {
  local name=$1 url=$2 commit=$3
  if [ -d "third_party/$name/.git" ]; then
    echo "$name already present, checking out $commit"
  else
    git clone --filter=blob:none "$url" "third_party/$name"
  fi
  git -C "third_party/$name" fetch --depth 1 origin "$commit" 2>/dev/null || git -C "third_party/$name" fetch origin
  git -C "third_party/$name" checkout -q "$commit"
  echo "$name @ $(git -C "third_party/$name" rev-parse --short HEAD)"
}

fetch whisper.cpp https://github.com/ggml-org/whisper.cpp "$WHISPER_COMMIT"
fetch llama.cpp   https://github.com/ggml-org/llama.cpp   "$LLAMA_COMMIT"
echo "Done. Open the project in Android Studio."
