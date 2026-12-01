#!/usr/bin/env bash
# Merge the LoRA adapter into the base model and produce a Q4_K_M GGUF for the app. PREPARED, NOT RUN YET.
#   bash merge_and_convert.sh Qwen/Qwen3-4B-Instruct-2507 out/khadija-lora/adapter
# Output: out/khadija-Q4_K_M.gguf  (copy it to the phone, then in the app: «عندي الملف على الموبايل»)
set -euo pipefail
BASE="${1:?base model id}"
ADAPTER="${2:?adapter dir}"
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$HERE/out"
LLAMA_COMMIT=b80ec40d090c71399d9eb42eed17f4575ddef97c   # same llama.cpp as the app

python - "$BASE" "$ADAPTER" "$OUT/merged" <<'PY'
import sys, torch
from peft import PeftModel
from transformers import AutoModelForCausalLM, AutoTokenizer
base, adapter, out = sys.argv[1:]
model = AutoModelForCausalLM.from_pretrained(base, torch_dtype=torch.float16, device_map="cpu")
model = PeftModel.from_pretrained(model, adapter).merge_and_unload()
model.save_pretrained(out, safe_serialization=True)
AutoTokenizer.from_pretrained(adapter).save_pretrained(out)
print(out)
PY

if [ ! -d "$OUT/llama.cpp" ]; then
  git init "$OUT/llama.cpp"
  git -C "$OUT/llama.cpp" remote add origin https://github.com/ggml-org/llama.cpp
  git -C "$OUT/llama.cpp" fetch --depth 1 origin "$LLAMA_COMMIT"
  git -C "$OUT/llama.cpp" checkout --quiet FETCH_HEAD
fi
pip install -q -r "$OUT/llama.cpp/requirements/requirements-convert_hf_to_gguf.txt"
python "$OUT/llama.cpp/convert_hf_to_gguf.py" "$OUT/merged" --outtype f16 --outfile "$OUT/khadija-f16.gguf"
cmake -S "$OUT/llama.cpp" -B "$OUT/llama.cpp/build" -DCMAKE_BUILD_TYPE=Release -DLLAMA_OPENSSL=OFF > /dev/null
cmake --build "$OUT/llama.cpp/build" --target llama-quantize -j "$(nproc)" > /dev/null
"$OUT/llama.cpp/build/bin/llama-quantize" "$OUT/khadija-f16.gguf" "$OUT/khadija-Q4_K_M.gguf" Q4_K_M
rm -f "$OUT/khadija-f16.gguf"
echo "$OUT/khadija-Q4_K_M.gguf"
