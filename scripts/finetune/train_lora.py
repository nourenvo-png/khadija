#!/usr/bin/env python3
"""QLoRA fine-tune of Khadija's base model on data/train.jsonl. PREPARED, NOT RUN YET.

Fits a free Google Colab T4 GPU (16 GB) for a 4B model in 4-bit.
  python train_lora.py --base Qwen/Qwen3-4B-Instruct-2507
  python train_lora.py --base google/gemma-3-4b-it        # needs accepting Gemma's license on Hugging Face

Output: out/<name>/adapter (LoRA weights only, a few dozen MB)
"""
from __future__ import annotations

import argparse
from pathlib import Path

HERE = Path(__file__).resolve().parent


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base", default="Qwen/Qwen3-4B-Instruct-2507")
    ap.add_argument("--data", default=str(HERE / "data"))
    ap.add_argument("--name", default="khadija-lora")
    ap.add_argument("--epochs", type=float, default=2)
    ap.add_argument("--lr", type=float, default=2e-4)
    ap.add_argument("--rank", type=int, default=16)
    ap.add_argument("--max-len", type=int, default=2048)
    a = ap.parse_args()

    import torch
    from datasets import load_dataset
    from peft import LoraConfig
    from transformers import AutoModelForCausalLM, AutoTokenizer, BitsAndBytesConfig
    from trl import SFTConfig, SFTTrainer

    files = {"train": str(Path(a.data) / "train.jsonl")}
    if (Path(a.data) / "val.jsonl").stat().st_size > 0:
        files["validation"] = str(Path(a.data) / "val.jsonl")
    ds = load_dataset("json", data_files=files).remove_columns(["source"])

    bf16 = torch.cuda.is_available() and torch.cuda.is_bf16_supported()
    dtype = torch.bfloat16 if bf16 else torch.float16
    tok = AutoTokenizer.from_pretrained(a.base)
    model = AutoModelForCausalLM.from_pretrained(
        a.base, torch_dtype=dtype, device_map="auto",
        quantization_config=BitsAndBytesConfig(load_in_4bit=True, bnb_4bit_quant_type="nf4",
                                               bnb_4bit_compute_dtype=dtype, bnb_4bit_use_double_quant=True))

    out = HERE / "out" / a.name
    trainer = SFTTrainer(
        model=model,
        processing_class=tok,
        train_dataset=ds["train"],
        eval_dataset=ds.get("validation"),
        peft_config=LoraConfig(r=a.rank, lora_alpha=2 * a.rank, lora_dropout=0.05, target_modules="all-linear", task_type="CAUSAL_LM"),
        args=SFTConfig(
            output_dir=str(out / "checkpoints"), num_train_epochs=a.epochs, learning_rate=a.lr,
            per_device_train_batch_size=1, gradient_accumulation_steps=8, max_length=a.max_len,
            lr_scheduler_type="cosine", warmup_ratio=0.05, logging_steps=10,
            eval_strategy="epoch" if "validation" in ds else "no", save_strategy="epoch",
            bf16=bf16, fp16=not bf16, gradient_checkpointing=True, report_to=[],
        ),
    )
    trainer.train()
    trainer.save_model(str(out / "adapter"))
    tok.save_pretrained(str(out / "adapter"))
    print(out / "adapter")


if __name__ == "__main__":
    main()
