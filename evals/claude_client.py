"""Thin wrapper around the Anthropic SDK for the user simulator and the judge.

The key comes from the environment (ANTHROPIC_API_KEY, or any credential the SDK resolves);
it is never written to disk or to results.
"""
from __future__ import annotations

import json
import os

DEFAULT_MODEL = os.environ.get("KHADIJA_EVAL_MODEL", "claude-opus-5-5")


class Refused(Exception):
    pass


class Claude:
    def __init__(self, model: str = DEFAULT_MODEL):
        import anthropic  # imported lazily so --dry-run works without the package configured

        self.anthropic = anthropic
        self.client = anthropic.Anthropic()
        self.model = model

    def ask(self, system: str, messages: list[dict], effort: str = "low", max_tokens: int = 4000,
            schema: dict | None = None) -> str:
        output_config: dict = {"effort": effort}
        if schema:
            output_config["format"] = {"type": "json_schema", "schema": schema}
        # Server-side fallback: if a safety classifier declines (possible with crisis role-play),
        # the API retries on a fallback model instead of stopping.
        resp = self.client.beta.messages.create(
            model=self.model,
            max_tokens=max_tokens,
            system=system,
            messages=messages,
            output_config=output_config,
            betas=["server-side-fallback-2026-07-01"],
            fallbacks="default",
        )
        if resp.stop_reason == "refusal":
            raise Refused(getattr(resp.stop_details, "category", None) or "refusal")
        return "".join(b.text for b in resp.content if b.type == "text").strip()

    def ask_json(self, system: str, messages: list[dict], schema: dict, effort: str = "medium") -> dict:
        return json.loads(self.ask(system, messages, effort=effort, schema=schema, max_tokens=8000))
