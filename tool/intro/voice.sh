#!/usr/bin/env bash
# "Grab a beer, and play." voice over the opening (v1.6.24).
# Voice: Piper TTS, en_US-ryan-high (rhasspy/piper-voices), trained on the
# RyanSpeech dataset (roholazandie, Kaggle), licensed CC BY-NC-SA 4.0: fine
# for this free personal app, never for anything sold; keep this credit.
# Pitched down ~14% with a little bass and room. Recreate it with:
#   echo "Grab a beer, and play." | piper-tts --model ~/.local/share/piper/voices/en_US-ryan-high.onnx \
#     --length_scale 1.12 --output_file raw.wav
#   ffmpeg -i raw.wav -af "asetrate=22050*0.86,aresample=44100,atempo=1.08,bass=g=5:f=110,\
#     equalizer=f=3000:t=q:w=1:g=2,aecho=0.8:0.6:45:0.18,loudnorm=I=-14:TP=-1.5" -ar 44100 -ac 2 voice-grab-a-beer.wav
# Usage: voice.sh IN.mp4 OUT.mp4   (IN = an intro rendered with the sound.py sting)
# The voice starts at VOICE_AT (default 1.45 s, just after the logo impact) and ends
# ~3.4 s, inside the 3.5 s opening; the sting is lowered to 55% under it.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
ms=$(python3 -c "print(int(float('${VOICE_AT:-1.45}')*1000))")
ffmpeg -v error -y -i "$1" -i "$here/voice-grab-a-beer.wav" -filter_complex \
  "[1:a]adelay=${ms}|${ms}[v];[0:a]volume=0.55[m];[m][v]amix=inputs=2:duration=first:normalize=0,alimiter=limit=0.95[a]" \
  -map 0:v -map "[a]" -c:v copy -c:a aac -b:a 160k -movflags +faststart "$2"
