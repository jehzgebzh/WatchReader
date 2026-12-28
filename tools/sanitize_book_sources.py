#!/usr/bin/env python3
"""Build WatchReader's bundled, offline-auditable Legado source pack.

The input is a user-provided Legado bookSource JSON array. This script keeps only
text sources that WatchReader's pure-HTTP rule provider can actually drive, removes
unsafe/unsupported entries and obvious adult-content matches, then writes:

* sanitized bookSource JSON for bundling in the APK
* SHA-256 hashes of removed base URLs (for upgrading from the earlier v1 bundle)
* a local audit report
"""
from __future__ import annotations

import argparse
import collections
import hashlib
import json
import re
from pathlib import Path


# Conservative content-safety lexicon. Matching is deliberately done over the
# whole source object, not only its display name, because a source URL or an
# explore category can itself contain explicit adult wording.
SENSITIVE_TERMS = [
    "18禁", "18+", "18＋", "🔞", "nsfw", "色情", "情色", "情慾", "情欲", "欲火", "色欲",
    "成人", "肉文", "肉棒", "肉便器", "h文", "h漫", "黄文", "黄色", "黄片", "毛片", "a片",
    "涩涩", "涩图", "色图", "羞羞", "禁漫", "里番", "本子", "乱伦", "亂倫", "萝莉", "蘿莉",
    "幼女", "熟女", "人妻", "巨乳", "爆乳", "无码", "無碼", "有码", "有碼", "调教", "調教",
    "约炮", "約炮", "裸聊", "淫", "嫖", "性爱", "性愛", "做爱", "做愛", "性交", "口交", "肛交",
    "床戏", "裸体", "裸體", "脱衣", "絲襪", "丝袜", "美腿", "福利姬", "微密", "探花", "偷拍",
    "三级片", "三级", "三級", "伦理片", "倫理片", "女优", "女優", "嫩穴", "嫩逼", "骚逼",
    "噴水", "喷水", "高潮", "强奸", "強姦", "轮奸", "迷奸", "群交", "乱交", "母狗", "骚货",
    "性奴", "叫床", "发情", "發情", "po18", "rouwen", "yuwang", "sesebooks", "alicesw2",
    "pdok", "requiemtls", "t.me/", "t．me/", "电报群", "敏感资源", "敏感",
]
SENSITIVE_RE = re.compile("|".join(re.escape(term) for term in SENSITIVE_TERMS), re.IGNORECASE)


def nested_string(obj: dict, dotted: str) -> str:
    value = obj
    for key in dotted.split("."):
        if not isinstance(value, dict):
            return ""
        value = value.get(key)
    return value.strip() if isinstance(value, str) else ""


def compact_json(obj: dict) -> str:
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"))


def has_unsupported_webview_or_login(obj: dict) -> bool:
    raw = compact_json(obj)
    return any(
        marker in raw
        for marker in ('"webView": true', '"webView":true', "'webView': true", '"loginCheckJs"')
    )


def classify(obj: dict) -> str | None:
    """Return the removal reason, or None when the source is safe and parseable."""
    if obj.get("bookSourceType") != 0:
        return "non_text_source_type"
    if not (
        nested_string(obj, "searchUrl")
        and nested_string(obj, "ruleSearch.bookList")
        and nested_string(obj, "ruleToc.chapterList")
        and nested_string(obj, "ruleContent.content")
    ):
        return "missing_required_parse_rule"
    if has_unsupported_webview_or_login(obj):
        return "unsupported_webview_or_login_js"
    if SENSITIVE_RE.search(compact_json(obj)):
        return "sensitive_content"
    return None


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("input", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--hashes", required=True, type=Path)
    parser.add_argument("--report", required=True, type=Path)
    args = parser.parse_args()

    data = json.loads(args.input.read_text(encoding="utf-8-sig"))
    if not isinstance(data, list) or not all(isinstance(x, dict) for x in data):
        raise SystemExit("input must be a JSON array of Legado book source objects")

    kept: list[dict] = []
    removed: list[dict] = []
    reasons = collections.Counter()
    for index, obj in enumerate(data):
        reason = classify(obj)
        if reason is None:
            kept.append(obj)
        else:
            reasons[reason] += 1
            removed.append(
                {
                    "index": index,
                    "name": obj.get("bookSourceName", ""),
                    "url": obj.get("bookSourceUrl", ""),
                    "reason": reason,
                }
            )

    assert len(kept) + len(removed) == len(data)
    assert kept, "refusing to write an empty book source pack"
    for obj in kept:
        assert classify(obj) is None

    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(kept, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    hashes = sorted(
        hashlib.sha256(str(item["url"]).strip().encode("utf-8")).hexdigest() for item in removed
    )
    args.hashes.parent.mkdir(parents=True, exist_ok=True)
    args.hashes.write_text("\n".join(hashes) + "\n", encoding="ascii")
    args.report.parent.mkdir(parents=True, exist_ok=True)
    report = {
        "input": str(args.input),
        "input_count": len(data),
        "kept_count": len(kept),
        "removed_count": len(removed),
        "removed_by_reason": dict(reasons),
        "removed_hashes_count": len(hashes),
        "removed": removed,
    }
    args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(
        f"kept={len(kept)} removed={len(removed)} reasons={dict(reasons)} "
        f"output={args.output} hashes={args.hashes} report={args.report}"
    )


if __name__ == "__main__":
    main()
